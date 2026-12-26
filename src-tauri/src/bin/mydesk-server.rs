//! Standalone backend (no Tauri window) for testing the HTTP hub:
//!   cargo run --bin mydesk-server
//! Serves http://127.0.0.1:8765 exactly like the in-app backend.
fn main() {
    mydesk_plus_lib::server::run_standalone();
}
