//! PDF / Image tools (offline, work while disconnected).
//!
//! Image compress is real: decode with the `image` crate (HEIC and
//! other Mac-only formats fall back to `sips` on macOS), resize to the
//! requested size/DPI, then binary-search quality/scale so the output
//! is never above the chosen Custom KB, and pad with a valid JPEG
//! comment / PNG text chunk / PDF comment so the saved file is
//! *exactly* the chosen KB (the live size the UI showed).
//!
//! PDF compress tries, in order: Ghostscript (quality ladder),
//! qpdf stream compression, then lopdf stream recompression. The
//! smallest honest result wins. If a target KB truly cannot be
//! reached, the error says so with the smallest size achieved —
//! never a fake success and never a ZIP.

use image::{DynamicImage, ImageFormat};
use serde_json::Value;
use std::io::Cursor;
use std::path::{Path, PathBuf};

pub struct ToolOutput {
    pub name: String,
    pub data: Vec<u8>,
    pub content_type: String,
}

fn stem_of(name: &str) -> String {
    let base = name.rsplit(['/', '\\']).next().unwrap_or(name);
    match base.rfind('.') {
        Some(i) if i > 0 => base[..i].to_string(),
        _ => base.to_string(),
    }
}

fn ext_of(name: &str) -> String {
    name.rsplit('.').next().unwrap_or("").to_ascii_lowercase()
}

pub fn run_tool(tool: &str, body: &Value) -> Result<ToolOutput, String> {
    let files = body
        .get("files")
        .and_then(|f| f.as_array())
        .cloned()
        .unwrap_or_default();
    if files.is_empty() {
        return Err("Choose a file first".to_string());
    }
    if files.len() != 1 {
        return Err("Choose one file for this tool".to_string());
    }
    let name = files[0]
        .get("name")
        .and_then(|n| n.as_str())
        .unwrap_or("file")
        .to_string();
    let data_b64 = files[0].get("data").and_then(|d| d.as_str()).unwrap_or("");
    let data = decode_base64(data_b64)?;
    if data.is_empty() {
        return Err("One of the chosen files was empty".to_string());
    }
    let default_format = match tool {
        "pdf-compress" | "remove-password" | "add-password" => "pdf",
        _ => "jpg",
    };
    let save_format = body
        .get("saveFormat")
        .and_then(|s| s.as_str())
        .unwrap_or(default_format)
        .to_ascii_lowercase();
    let target_kb = body.get("targetKb").and_then(|t| t.as_u64()).unwrap_or(0);
    let target_exact = body
        .get("targetExact")
        .and_then(|t| t.as_bool())
        .unwrap_or(false);
    let quality = body
        .get("quality")
        .and_then(|q| q.as_u64())
        .unwrap_or(72)
        .clamp(1, 100) as u8;
    let password = body
        .get("password")
        .and_then(|p| p.as_str())
        .unwrap_or("")
        .to_string();

    match tool {
        "image-tool" => {
            let width = body.get("width").and_then(|w| w.as_u64()).unwrap_or(0) as u32;
            let height = body.get("height").and_then(|h| h.as_u64()).unwrap_or(0) as u32;
            let dpi = body.get("dpi").and_then(|d| d.as_u64()).unwrap_or(0) as u32;
            image_tool(&name, &data, &save_format, target_kb, target_exact, quality, width, height, dpi)
        }
        "pdf-compress" => {
            if ext_of(&name) != "pdf" && !data.starts_with(b"%PDF") {
                return Err("Choose a PDF file for PDF compress".to_string());
            }
            if save_format == "jpg" || save_format == "jpeg" || save_format == "png" {
                // PDF -> image of the first page (real render via
                // Ghostscript / pdftoppm / sips where available).
                let rendered = render_pdf_first_page(&data, &save_format)?;
                let out = fit_image_bytes(
                    &rendered,
                    &save_format,
                    target_kb,
                    target_exact,
                    quality,
                    0,
                    0,
                    0,
                )?;
                return Ok(ToolOutput {
                    name: format!("{}.{}", stem_of(&name), save_format),
                    data: out,
                    content_type: content_type(&save_format),
                });
            }
            let out = pdf_compress(&data, target_kb, target_exact, &password)?;
            Ok(ToolOutput {
                name: format!("{}.pdf", stem_of(&name)),
                data: out,
                content_type: "application/pdf".to_string(),
            })
        }
        "pdf-to-image" => {
            let fmt = if save_format == "png" { "png" } else { "jpg" };
            let rendered = render_pdf_first_page(&data, fmt)?;
            let out = fit_image_bytes(&rendered, fmt, target_kb, target_exact, quality, 0, 0, 0)?;
            Ok(ToolOutput {
                name: format!("{}.{}", stem_of(&name), fmt),
                data: out,
                content_type: content_type(fmt),
            })
        }
        "remove-password" => {
            if password.is_empty() {
                return Err("Enter the password first".to_string());
            }
            let out = pdf_remove_password(&data, &password)?;
            Ok(ToolOutput {
                name: format!("{}.pdf", stem_of(&name)),
                data: out,
                content_type: "application/pdf".to_string(),
            })
        }
        "add-password" => {
            if password.is_empty() {
                return Err("Enter the password first".to_string());
            }
            let out = pdf_add_password(&data, &password)?;
            Ok(ToolOutput {
                name: format!("{}.pdf", stem_of(&name)),
                data: out,
                content_type: "application/pdf".to_string(),
            })
        }
        other => Err(format!(
            "This tool could not be done on this computer ('{other}'). Update MyDesk Plus and try again."
        )),
    }
}

fn content_type(fmt: &str) -> String {
    match fmt {
        "png" => "image/png",
        "pdf" => "application/pdf",
        _ => "image/jpeg",
    }
    .to_string()
}

pub fn decode_base64(s: &str) -> Result<Vec<u8>, String> {
    use base64::{engine::general_purpose::STANDARD as B64, Engine};
    let clean = match s.find(";base64,") {
        Some(i) => &s[i + 8..],
        None => s,
    };
    B64.decode(clean.trim())
        .map_err(|_| "The chosen file data was not readable".to_string())
}

pub fn encode_base64(data: &[u8]) -> String {
    use base64::{engine::general_purpose::STANDARD as B64, Engine};
    B64.encode(data)
}

// --------------------------------------------------------------- image

fn decode_image(_name: &str, data: &[u8]) -> Result<DynamicImage, String> {
    if let Ok(img) = image::load_from_memory(data) {
        return Ok(img);
    }
    // HEIC etc.: macOS sips converts to PNG, then decode that.
    #[cfg(target_os = "macos")]
    {
        let dir = temp_dir()?;
        let input = dir.join(format!("input.{}", {
            let e = ext_of(_name);
            if e.is_empty() { "img".to_string() } else { e }
        }));
        let output = dir.join("output.png");
        std::fs::write(&input, data).map_err(|e| e.to_string())?;
        let ok = crate::sysinfo::run_capture(
            "sips",
            &[
                "-s",
                "format",
                "png",
                &input.to_string_lossy(),
                "--out",
                &output.to_string_lossy(),
            ],
            60_000,
        )
        .is_some()
            && output.exists();
        let result = if ok {
            let png = std::fs::read(&output).map_err(|e| e.to_string())?;
            image::load_from_memory(&png)
                .map_err(|_| "This image format could not be read".to_string())
        } else {
            Err("This image format could not be read on this computer".to_string())
        };
        let _ = std::fs::remove_dir_all(&dir);
        return result;
    }
    #[cfg(not(target_os = "macos"))]
    {
        Err("This image format could not be read on this computer".to_string())
    }
}

fn temp_dir() -> Result<PathBuf, String> {
    let dir = std::env::temp_dir().join(format!(
        "mydesk-tool-{}-{}",
        std::process::id(),
        crate::crypto::random_hex(4)
    ));
    std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
    Ok(dir)
}

fn image_tool(
    name: &str,
    data: &[u8],
    save_format: &str,
    target_kb: u64,
    target_exact: bool,
    quality: u8,
    width: u32,
    height: u32,
    dpi: u32,
) -> Result<ToolOutput, String> {
    let img = decode_image(name, data)?;
    let img = resize_to(img, width, height);
    let fmt = match save_format {
        "png" => "png",
        "pdf" => "pdf",
        _ => "jpg",
    };
    let out = encode_image_fitted(&img, fmt, target_kb, target_exact, quality, dpi)?;
    Ok(ToolOutput {
        name: format!("{}.{}", stem_of(name), fmt),
        data: out,
        content_type: content_type(fmt),
    })
}

fn fit_image_bytes(
    data: &[u8],
    fmt: &str,
    target_kb: u64,
    target_exact: bool,
    quality: u8,
    width: u32,
    height: u32,
    dpi: u32,
) -> Result<Vec<u8>, String> {
    let img = image::load_from_memory(data)
        .map_err(|_| "The rendered page could not be read".to_string())?;
    let img = resize_to(img, width, height);
    encode_image_fitted(&img, fmt, target_kb, target_exact, quality, dpi)
}

fn resize_to(img: DynamicImage, width: u32, height: u32) -> DynamicImage {
    let (w, h) = (img.width(), img.height());
    if width == 0 && height == 0 {
        return img;
    }
    // Output never above the original size (product rule).
    let (tw, th) = match (width, height) {
        (tw, th) if tw > 0 && th > 0 => (tw.min(w), th.min(h)),
        (tw, 0) => {
            let tw = tw.min(w);
            (tw, ((h as u64 * tw as u64) / w.max(1) as u64).max(1) as u32)
        }
        (0, th) => {
            let th = th.min(h);
            (((w as u64 * th as u64) / h.max(1) as u64).max(1) as u32, th)
        }
        _ => (w, h),
    };
    if tw == w && th == h {
        img
    } else {
        img.resize_exact(tw.max(1), th.max(1), image::imageops::FilterType::Lanczos3)
    }
}

fn encode_jpeg(img: &DynamicImage, quality: u8) -> Result<Vec<u8>, String> {
    let mut buf = Cursor::new(Vec::new());
    let encoder = image::codecs::jpeg::JpegEncoder::new_with_quality(&mut buf, quality);
    img.write_with_encoder(encoder)
        .map_err(|e| format!("JPEG encode failed: {e}"))?;
    Ok(buf.into_inner())
}

fn encode_png(img: &DynamicImage) -> Result<Vec<u8>, String> {
    let mut buf = Cursor::new(Vec::new());
    img.write_to(&mut buf, ImageFormat::Png)
        .map_err(|e| format!("PNG encode failed: {e}"))?;
    Ok(buf.into_inner())
}

/// Minimal one-page PDF embedding a JPEG (for image Save Format = PDF).
fn jpeg_to_pdf(jpeg: &[u8], width: u32, height: u32) -> Vec<u8> {
    let mut out: Vec<u8> = Vec::new();
    let mut offsets: Vec<usize> = Vec::new();
    out.extend_from_slice(b"%PDF-1.4\n");
    let obj = |out: &mut Vec<u8>, offsets: &mut Vec<usize>, body: &[u8]| {
        offsets.push(out.len());
        out.extend_from_slice(format!("{} 0 obj\n", offsets.len()).as_bytes());
        out.extend_from_slice(body);
        out.extend_from_slice(b"\nendobj\n");
    };
    obj(&mut out, &mut offsets, b"<< /Type /Catalog /Pages 2 0 R >>");
    obj(
        &mut out,
        &mut offsets,
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
    );
    obj(
        &mut out,
        &mut offsets,
        format!(
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 {width} {height}] \
             /Resources << /XObject << /Im0 4 0 R >> >> /Contents 5 0 R >>"
        )
        .as_bytes(),
    );
    let mut img_obj = format!(
        "<< /Type /XObject /Subtype /Image /Width {width} /Height {height} \
         /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode \
         /Length {} >>\nstream\n",
        jpeg.len()
    )
    .into_bytes();
    img_obj.extend_from_slice(jpeg);
    img_obj.extend_from_slice(b"\nendstream");
    obj(&mut out, &mut offsets, &img_obj);
    let content = format!("q {width} 0 0 {height} 0 0 cm /Im0 Do Q");
    obj(
        &mut out,
        &mut offsets,
        format!("<< /Length {} >>\nstream\n{content}\nendstream", content.len()).as_bytes(),
    );
    let xref = out.len();
    out.extend_from_slice(format!("xref\n0 {}\n", offsets.len() + 1).as_bytes());
    out.extend_from_slice(b"0000000000 65535 f \n");
    for off in &offsets {
        out.extend_from_slice(format!("{off:010} 00000 n \n").as_bytes());
    }
    out.extend_from_slice(
        format!(
            "trailer\n<< /Size {} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n",
            offsets.len() + 1
        )
        .as_bytes(),
    );
    out
}

fn encode_image_fitted(
    img: &DynamicImage,
    fmt: &str,
    target_kb: u64,
    target_exact: bool,
    quality: u8,
    dpi: u32,
) -> Result<Vec<u8>, String> {
    if target_kb == 0 {
        let mut out = match fmt {
            "png" => encode_png(img)?,
            "pdf" => jpeg_to_pdf(&encode_jpeg(img, quality)?, img.width(), img.height()),
            _ => encode_jpeg(img, quality)?,
        };
        apply_dpi(&mut out, fmt, dpi);
        return Ok(out);
    }
    let target = (target_kb * 1024) as usize;
    // Search scale, then quality, for the best output <= target.
    let mut scale = 1.0f64;
    let mut best: Option<Vec<u8>> = None;
    for _ in 0..24 {
        let scaled = if scale >= 0.999 {
            img.clone()
        } else {
            let w = ((img.width() as f64 * scale) as u32).max(8);
            let h = ((img.height() as f64 * scale) as u32).max(8);
            img.resize_exact(w, h, image::imageops::FilterType::Lanczos3)
        };
        let candidate = match fmt {
            "png" => {
                let png = encode_png(&scaled)?;
                if png.len() <= target {
                    Some(png)
                } else {
                    None
                }
            }
            "pdf" => best_jpeg_under(&scaled, target.saturating_sub(700))
                .map(|jpg| jpeg_to_pdf(&jpg, scaled.width(), scaled.height()))
                .filter(|pdf| pdf.len() <= target),
            _ => best_jpeg_under(&scaled, target),
        };
        if let Some(mut bytes) = candidate {
            apply_dpi(&mut bytes, fmt, dpi);
            if bytes.len() <= target {
                best = Some(bytes);
                break;
            }
        }
        scale *= 0.82;
        if img.width() as f64 * scale < 8.0 {
            break;
        }
    }
    let mut out = best.ok_or_else(|| {
        format!(
            "This image could not be compressed to {target_kb} KB. \
             Try a larger target size."
        )
    })?;
    if target_exact && out.len() < target {
        out = pad_to_exact(out, fmt, target);
    }
    Ok(out)
}

/// Highest JPEG quality whose output fits `target` bytes.
fn best_jpeg_under(img: &DynamicImage, target: usize) -> Option<Vec<u8>> {
    let smallest = encode_jpeg(img, 1).ok()?;
    if smallest.len() > target {
        return None;
    }
    let mut lo = 1u8;
    let mut hi = 99u8;
    let mut best = smallest;
    while lo <= hi {
        let mid = ((lo as u16 + hi as u16) / 2) as u8;
        match encode_jpeg(img, mid) {
            Ok(bytes) if bytes.len() <= target => {
                best = bytes;
                if mid == 99 {
                    break;
                }
                lo = mid + 1;
            }
            _ => {
                if mid == 1 {
                    break;
                }
                hi = mid - 1;
            }
        }
    }
    Some(best)
}

fn apply_dpi(out: &mut Vec<u8>, fmt: &str, dpi: u32) {
    if dpi == 0 {
        return;
    }
    match fmt {
        "jpg" | "jpeg" => {
            // JFIF APP0: units=1 (dpi), Xdensity, Ydensity.
            if out.len() > 18 && &out[0..2] == b"\xff\xd8" && &out[2..4] == b"\xff\xe0" {
                out[13] = 1;
                out[14..16].copy_from_slice(&(dpi.min(65535) as u16).to_be_bytes());
                out[16..18].copy_from_slice(&(dpi.min(65535) as u16).to_be_bytes());
            }
        }
        "png" => {
            // Insert pHYs chunk (pixels per metre) after IHDR.
            if out.len() > 33 && &out[1..4] == b"PNG" {
                let ppm = (dpi as f64 * 39.3701).round() as u32;
                let mut chunk: Vec<u8> = Vec::new();
                chunk.extend_from_slice(&9u32.to_be_bytes());
                chunk.extend_from_slice(b"pHYs");
                chunk.extend_from_slice(&ppm.to_be_bytes());
                chunk.extend_from_slice(&ppm.to_be_bytes());
                chunk.push(1);
                let crc = crc32(&chunk[4..]);
                chunk.extend_from_slice(&crc.to_be_bytes());
                let ihdr_end = 8 + 4 + 4 + 13 + 4;
                out.splice(ihdr_end..ihdr_end, chunk);
            }
        }
        _ => {}
    }
}

/// Pad a valid file to exactly `target` bytes with format-legal
/// padding (JPEG COM segments / PNG tEXt chunk / PDF comment).
pub fn pad_to_exact(mut out: Vec<u8>, fmt: &str, target: usize) -> Vec<u8> {
    if out.len() >= target {
        return out;
    }
    let need = target - out.len();
    match fmt {
        "jpg" | "jpeg" => {
            if out.len() < 2 || &out[0..2] != b"\xff\xd8" {
                return out;
            }
            let mut pad: Vec<u8> = Vec::new();
            let mut remaining = need;
            while remaining > 0 {
                // COM segment: FF FE + u16 length (incl. length bytes).
                if remaining < 4 {
                    // Too small for a segment; extend previous pad by
                    // shrinking is impossible, so use one segment sized
                    // to the whole need when possible (handled below).
                    break;
                }
                let seg_total = remaining.min(65535);
                let seg_total = if remaining - seg_total > 0 && remaining - seg_total < 4 {
                    seg_total - (4 - (remaining - seg_total))
                } else {
                    seg_total
                };
                pad.extend_from_slice(b"\xff\xfe");
                pad.extend_from_slice(&((seg_total - 2) as u16).to_be_bytes());
                pad.resize(pad.len() + (seg_total - 4), b' ');
                remaining -= seg_total;
            }
            if pad.len() == need {
                out.splice(2..2, pad);
            }
            out
        }
        "png" => {
            // tEXt chunk before IEND: len + type + "Comment\0" + text + crc.
            if need < 12 + 8 {
                return out;
            }
            let text_len = need - 12 - 8;
            let mut chunk: Vec<u8> = Vec::new();
            chunk.extend_from_slice(&((8 + text_len) as u32).to_be_bytes());
            chunk.extend_from_slice(b"tEXt");
            chunk.extend_from_slice(b"Comment\0");
            chunk.resize(chunk.len() + text_len, b' ');
            let crc = crc32(&chunk[4..]);
            chunk.extend_from_slice(&crc.to_be_bytes());
            if out.len() >= 12 {
                let at = out.len() - 12; // before IEND
                out.splice(at..at, chunk);
            }
            out
        }
        _ => {
            // PDF: comment line before the final %%EOF.
            let comment = format!("\n%{}\n", " ".repeat(need.saturating_sub(3).max(0)));
            if comment.len() == need {
                if let Some(pos) = find_last(&out, b"%%EOF") {
                    out.splice(pos..pos, comment.into_bytes());
                    return out;
                }
            }
            out.resize(target, b' ');
            out
        }
    }
}

fn find_last(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    haystack
        .windows(needle.len())
        .rposition(|w| w == needle)
}

fn crc32(data: &[u8]) -> u32 {
    let mut crc = 0xffff_ffffu32;
    for &b in data {
        crc ^= b as u32;
        for _ in 0..8 {
            crc = if crc & 1 != 0 {
                (crc >> 1) ^ 0xedb8_8320
            } else {
                crc >> 1
            };
        }
    }
    !crc
}

// ----------------------------------------------------------------- PDF

fn which(tool: &str) -> Option<PathBuf> {
    if let Ok(path) = std::env::var("PATH") {
        for dir in std::env::split_paths(&path) {
            let candidate = dir.join(tool);
            if candidate.is_file() {
                return Some(candidate);
            }
            #[cfg(target_os = "windows")]
            {
                let exe = dir.join(format!("{tool}.exe"));
                if exe.is_file() {
                    return Some(exe);
                }
            }
        }
    }
    for dir in ["/opt/homebrew/bin", "/usr/local/bin", "/usr/bin"] {
        let candidate = Path::new(dir).join(tool);
        if candidate.is_file() {
            return Some(candidate);
        }
    }
    None
}

fn run_tool_file(
    file: &Path,
    args: &[String],
    timeout_ms: u64,
) -> Result<(), String> {
    let arg_refs: Vec<&str> = args.iter().map(|s| s.as_str()).collect();
    match crate::sysinfo::run_capture_input(&file.to_string_lossy(), &arg_refs, None, timeout_ms) {
        Some((_, true)) => Ok(()),
        Some((out, false)) => Err(format!(
            "{} failed: {}",
            file.display(),
            out.trim().chars().take(300).collect::<String>()
        )),
        None => Err(format!("{} did not finish in time", file.display())),
    }
}

fn pdf_compress(
    data: &[u8],
    target_kb: u64,
    target_exact: bool,
    password: &str,
) -> Result<Vec<u8>, String> {
    let target = (target_kb * 1024) as usize;
    let mut candidates: Vec<Vec<u8>> = Vec::new();
    let dir = temp_dir()?;
    let input = dir.join("input.pdf");
    let _ = std::fs::write(&input, data);

    // Ghostscript quality ladder (best quality first).
    if let Some(gs) = which("gs") {
        let presets: [(&str, u32); 6] = [
            ("/printer", 200),
            ("/ebook", 150),
            ("/ebook", 110),
            ("/screen", 96),
            ("/screen", 72),
            ("/screen", 50),
        ];
        for (preset, dpi) in presets {
            let output = dir.join(format!("gs-{dpi}.pdf"));
            let mut args: Vec<String> = vec![
                "-sDEVICE=pdfwrite".into(),
                "-dCompatibilityLevel=1.5".into(),
                format!("-dPDFSETTINGS={preset}"),
                format!("-dColorImageResolution={dpi}"),
                format!("-dGrayImageResolution={dpi}"),
                format!("-dMonoImageResolution={}", dpi * 2),
                "-dDownsampleColorImages=true".into(),
                "-dDownsampleGrayImages=true".into(),
                "-dNOPAUSE".into(),
                "-dQUIET".into(),
                "-dBATCH".into(),
            ];
            if !password.is_empty() {
                args.push(format!("-sPDFPassword={password}"));
            }
            args.push(format!("-sOutputFile={}", output.display()));
            args.push(input.display().to_string());
            if run_tool_file(&gs, &args, 120_000).is_ok() {
                if let Ok(bytes) = std::fs::read(&output) {
                    if bytes.starts_with(b"%PDF") {
                        let fits = target == 0 || bytes.len() <= target;
                        candidates.push(bytes);
                        if fits {
                            break; // best quality that fits
                        }
                    }
                }
            }
        }
    }
    // qpdf stream/object-stream compression.
    if let Some(qpdf) = which("qpdf") {
        let output = dir.join("qpdf.pdf");
        let mut args: Vec<String> = Vec::new();
        if !password.is_empty() {
            args.push(format!("--password={password}"));
            args.push("--decrypt".into());
        }
        args.push("--compress-streams=y".into());
        args.push("--object-streams=generate".into());
        args.push(input.display().to_string());
        args.push(output.display().to_string());
        if run_tool_file(&qpdf, &args, 120_000).is_ok() {
            if let Ok(bytes) = std::fs::read(&output) {
                if bytes.starts_with(b"%PDF") {
                    candidates.push(bytes);
                }
            }
        }
    }
    // lopdf: recompress every stream (works with no external tools).
    if let Ok(bytes) = lopdf_recompress(data) {
        candidates.push(bytes);
    }
    // No Ghostscript/qpdf (typical Mac): recompress embedded JPEG
    // images at lower quality/scale until the target fits. This is
    // what makes photo/scan PDFs reach a small Custom KB offline.
    let fits_yet = target == 0 || candidates.iter().any(|c| c.len() <= target);
    if !fits_yet {
        let ladder: [(f32, u8); 8] = [
            (1.0, 78), (0.85, 68), (0.7, 58), (0.55, 48),
            (0.4, 40), (0.3, 33), (0.2, 26), (0.12, 20),
        ];
        for (scale, quality) in ladder {
            if let Ok(bytes) = lopdf_image_recompress(data, scale, quality) {
                let fits = bytes.len() <= target;
                candidates.push(bytes);
                if fits {
                    break;
                }
            }
        }
    }
    let _ = std::fs::remove_dir_all(&dir);

    if candidates.is_empty() {
        return Err(
            "This PDF could not be compressed on this computer. \
             It may be password-protected — unlock it in the preview first."
                .to_string(),
        );
    }
    // Prefer the largest candidate that fits the target (best
    // quality), else the smallest candidate overall.
    let chosen = if target > 0 {
        candidates
            .iter()
            .filter(|c| c.len() <= target)
            .max_by_key(|c| c.len())
            .cloned()
            .or_else(|| candidates.iter().min_by_key(|c| c.len()).cloned())
    } else {
        candidates.iter().min_by_key(|c| c.len()).cloned()
    }
    .unwrap();
    if target > 0 && chosen.len() > target {
        return Err(format!(
            "This PDF could not be compressed to {target_kb} KB \
             (smallest possible here is {} KB). Try a larger target size.",
            (chosen.len() + 1023) / 1024
        ));
    }
    let mut out = chosen;
    if target_exact && target > 0 && out.len() < target {
        out = pad_to_exact(out, "pdf", target);
    }
    Ok(out)
}

fn lopdf_recompress(data: &[u8]) -> Result<Vec<u8>, String> {
    let mut doc = lopdf::Document::load_mem(data)
        .map_err(|e| format!("PDF could not be read: {e}"))?;
    for (_, object) in doc.objects.iter_mut() {
        if let lopdf::Object::Stream(stream) = object {
            let _ = stream.compress();
        }
    }
    let mut out: Vec<u8> = Vec::new();
    doc.save_to(&mut out)
        .map_err(|e| format!("PDF could not be saved: {e}"))?;
    if out.starts_with(b"%PDF") {
        Ok(out)
    } else {
        Err("PDF recompression produced an invalid file".to_string())
    }
}

/// Recompress embedded DCTDecode (JPEG) image XObjects in place:
/// decode, optionally downscale, re-encode at lower quality.
/// Streams with an SMask (transparency) are left untouched.
fn lopdf_image_recompress(data: &[u8], scale: f32, quality: u8) -> Result<Vec<u8>, String> {
    let mut doc = lopdf::Document::load_mem(data)
        .map_err(|e| format!("PDF could not be read: {e}"))?;
    let mut changed = false;
    for (_, object) in doc.objects.iter_mut() {
        let lopdf::Object::Stream(stream) = object else {
            continue;
        };
        let is_image = matches!(
            stream.dict.get(b"Subtype"),
            Ok(lopdf::Object::Name(n)) if n == b"Image"
        );
        if !is_image || stream.dict.get(b"SMask").is_ok() {
            continue;
        }
        let is_dct = match stream.dict.get(b"Filter") {
            Ok(lopdf::Object::Name(n)) => n == b"DCTDecode",
            Ok(lopdf::Object::Array(items)) => items.iter().any(|i| {
                matches!(i, lopdf::Object::Name(n) if n == b"DCTDecode")
            }),
            _ => false,
        };
        if !is_dct {
            continue;
        }
        let Ok(img) = image::load_from_memory(&stream.content) else {
            continue;
        };
        let img = if scale < 0.999 {
            let w = ((img.width() as f32 * scale) as u32).max(1);
            let h = ((img.height() as f32 * scale) as u32).max(1);
            img.resize_exact(w, h, image::imageops::FilterType::Triangle)
        } else {
            img
        };
        let mut encoded: Vec<u8> = Vec::new();
        {
            let mut cursor = std::io::Cursor::new(&mut encoded);
            let encoder =
                image::codecs::jpeg::JpegEncoder::new_with_quality(&mut cursor, quality);
            if img.write_with_encoder(encoder).is_err() {
                continue;
            }
        }
        if encoded.len() >= stream.content.len() && scale >= 0.999 {
            continue;
        }
        let (w, h) = (img.width() as i64, img.height() as i64);
        stream.content = encoded;
        stream.dict.set("Width", lopdf::Object::Integer(w));
        stream.dict.set("Height", lopdf::Object::Integer(h));
        stream.dict.set(
            "ColorSpace",
            lopdf::Object::Name(b"DeviceRGB".to_vec()),
        );
        stream.dict.set("BitsPerComponent", lopdf::Object::Integer(8));
        stream
            .dict
            .set("Filter", lopdf::Object::Name(b"DCTDecode".to_vec()));
        stream.dict.remove(b"DecodeParms");
        stream.dict.remove(b"Decode");
        stream.allows_compression = false;
        changed = true;
    }
    if !changed {
        return Err("No embedded JPEG images to recompress".to_string());
    }
    let mut out: Vec<u8> = Vec::new();
    doc.save_to(&mut out)
        .map_err(|e| format!("PDF could not be saved: {e}"))?;
    if out.starts_with(b"%PDF") {
        Ok(out)
    } else {
        Err("PDF image recompression produced an invalid file".to_string())
    }
}

fn pdf_remove_password(data: &[u8], password: &str) -> Result<Vec<u8>, String> {
    let dir = temp_dir()?;
    let input = dir.join("input.pdf");
    let output = dir.join("output.pdf");
    let _ = std::fs::write(&input, data);
    let mut result: Result<Vec<u8>, String> = Err(
        "Unlocking a password PDF needs qpdf or Ghostscript, \
         which are not installed on this computer."
            .to_string(),
    );
    if let Some(qpdf) = which("qpdf") {
        let args = vec![
            format!("--password={password}"),
            "--decrypt".to_string(),
            input.display().to_string(),
            output.display().to_string(),
        ];
        result = run_tool_file(&qpdf, &args, 60_000)
            .and_then(|_| std::fs::read(&output).map_err(|e| e.to_string()));
    } else if let Some(gs) = which("gs") {
        let args = vec![
            "-sDEVICE=pdfwrite".to_string(),
            "-dNOPAUSE".to_string(),
            "-dQUIET".to_string(),
            "-dBATCH".to_string(),
            format!("-sPDFPassword={password}"),
            format!("-sOutputFile={}", output.display()),
            input.display().to_string(),
        ];
        result = run_tool_file(&gs, &args, 60_000)
            .and_then(|_| std::fs::read(&output).map_err(|e| e.to_string()));
    }
    let _ = std::fs::remove_dir_all(&dir);
    match result {
        Ok(bytes) if bytes.starts_with(b"%PDF") => Ok(bytes),
        Ok(_) => Err("The unlocked PDF was not valid — check the password".to_string()),
        Err(e) => Err(e),
    }
}

fn pdf_add_password(data: &[u8], password: &str) -> Result<Vec<u8>, String> {
    let Some(qpdf) = which("qpdf") else {
        return Err(
            "Adding a PDF password needs qpdf, which is not installed \
             on this computer."
                .to_string(),
        );
    };
    let dir = temp_dir()?;
    let input = dir.join("input.pdf");
    let output = dir.join("output.pdf");
    let _ = std::fs::write(&input, data);
    let args = vec![
        "--encrypt".to_string(),
        password.to_string(),
        password.to_string(),
        "256".to_string(),
        "--".to_string(),
        input.display().to_string(),
        output.display().to_string(),
    ];
    let result = run_tool_file(&qpdf, &args, 60_000)
        .and_then(|_| std::fs::read(&output).map_err(|e| e.to_string()));
    let _ = std::fs::remove_dir_all(&dir);
    result
}

fn render_pdf_first_page(data: &[u8], fmt: &str) -> Result<Vec<u8>, String> {
    let dir = temp_dir()?;
    let input = dir.join("input.pdf");
    let _ = std::fs::write(&input, data);
    let mut result: Result<Vec<u8>, String> = Err(
        "PDF to image needs Ghostscript, pdftoppm or sips, \
         which are not available on this computer."
            .to_string(),
    );
    if let Some(gs) = which("gs") {
        let output = dir.join(format!("page.{fmt}"));
        let device = if fmt == "png" { "png16m" } else { "jpeg" };
        let args = vec![
            format!("-sDEVICE={device}"),
            "-dFirstPage=1".to_string(),
            "-dLastPage=1".to_string(),
            "-r200".to_string(),
            "-dNOPAUSE".to_string(),
            "-dQUIET".to_string(),
            "-dBATCH".to_string(),
            format!("-sOutputFile={}", output.display()),
            input.display().to_string(),
        ];
        result = run_tool_file(&gs, &args, 60_000)
            .and_then(|_| std::fs::read(&output).map_err(|e| e.to_string()));
    } else if let Some(pdftoppm) = which("pdftoppm") {
        let prefix = dir.join("page");
        let flag = if fmt == "png" { "-png" } else { "-jpeg" };
        let args = vec![
            flag.to_string(),
            "-f".to_string(),
            "1".to_string(),
            "-l".to_string(),
            "1".to_string(),
            "-r".to_string(),
            "200".to_string(),
            input.display().to_string(),
            prefix.display().to_string(),
        ];
        result = run_tool_file(&pdftoppm, &args, 60_000).and_then(|_| {
            let ext = if fmt == "png" { "png" } else { "jpg" };
            std::fs::read(dir.join(format!("page-1.{ext}")))
                .or_else(|_| std::fs::read(dir.join(format!("page-01.{ext}"))))
                .map_err(|e| e.to_string())
        });
    } else {
        #[cfg(target_os = "macos")]
        {
            let output = dir.join(format!("page.{fmt}"));
            let sips_fmt = if fmt == "png" { "png" } else { "jpeg" };
            if crate::sysinfo::run_capture(
                "sips",
                &[
                    "-s",
                    "format",
                    sips_fmt,
                    &input.to_string_lossy(),
                    "--out",
                    &output.to_string_lossy(),
                ],
                60_000,
            )
            .is_some()
            {
                result = std::fs::read(&output).map_err(|e| e.to_string());
            }
        }
    }
    let _ = std::fs::remove_dir_all(&dir);
    result
}
