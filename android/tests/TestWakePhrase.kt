package com.rn.twindesk

// Voice Wake phrase test (rn v1.0.9): default
// "Hey Desk", phrase+command, sirf phrase, galat
// boli par match nahi. Run:
// android/tests/run_wake_phrase_test.sh

var passed = 0
var failed = 0

fun check(name: String, cond: Boolean) {
    if (cond) { passed++; println("PASS $name") }
    else { failed++; println("FAIL $name") }
}

fun main() {
    check("default phrase Hey Desk",
        WakePhrase.DEFAULT_PHRASE == "Hey Desk")
    check("exact phrase, command baad mein aayega",
        WakePhrase.commandAfterPhrase(
            "Hey Desk", "Hey Desk") == "")
    check("phrase + command ek boli mein",
        WakePhrase.commandAfterPhrase(
            "Hey Desk open Tools", "Hey Desk") ==
            "open tools")
    check("punctuation/case farak nahi",
        WakePhrase.commandAfterPhrase(
            "hey, desk! Search report", "Hey Desk") ==
            "search report")
    check("boli ke beech phrase",
        WakePhrase.commandAfterPhrase(
            "please Hey Desk open Browser",
            "Hey Desk") == "open browser")
    check("please hata kar command",
        WakePhrase.commandAfterPhrase(
            "Hey Desk please open Tools",
            "Hey Desk") == "open tools")
    check("bina phrase match nahi",
        WakePhrase.commandAfterPhrase(
            "open Tools", "Hey Desk") == null)
    check("aadha phrase match nahi",
        WakePhrase.commandAfterPhrase(
            "Hey open Tools", "Hey Desk") == null)
    check("shabd ke andar phrase match nahi",
        WakePhrase.commandAfterPhrase(
            "Hey Desktop open Tools",
            "Hey Desk") == null)
    check("badla hua phrase chalta hai",
        WakePhrase.commandAfterPhrase(
            "Hello MyDesk open Files",
            "Hello MyDesk") == "open files")
    check("purana phrase naye par match nahi",
        WakePhrase.commandAfterPhrase(
            "Hey Desk open Files",
            "Hello MyDesk") == null)
    check("khaali boli match nahi",
        WakePhrase.commandAfterPhrase(
            "", "Hey Desk") == null)
    check("chhota phrase invalid",
        !WakePhrase.isValidPhrase("Hi"))
    check("sahi phrase valid",
        WakePhrase.isValidPhrase("Hey Desk"))
    check("matches helper",
        WakePhrase.matches("Hey Desk", "Hey Desk") &&
            !WakePhrase.matches("hello", "Hey Desk"))

    println("WakePhrase: $passed passed, $failed failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}
