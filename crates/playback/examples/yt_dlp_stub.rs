//! Stand-in extractor for `prepared_then_cold_probe`: records what it was asked
//! for, then prints the fixed answer stored beside it. No network access.
use std::io::Write;

fn main() {
    let program = std::env::current_exe().expect("own path");
    let directory = program.parent().expect("own directory");
    let source = std::env::args().next_back().unwrap_or_default();
    let mut calls = std::fs::OpenOptions::new()
        .append(true)
        .create(true)
        .open(directory.join("calls.txt"))
        .expect("call log");
    writeln!(calls, "{source}").expect("call log");
    std::thread::sleep(std::time::Duration::from_millis(300));
    print!(
        "{}",
        std::fs::read_to_string(directory.join("answer.json")).expect("stored answer")
    );
}
