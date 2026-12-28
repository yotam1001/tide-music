//! Stand-in extractor for `prepared_then_cold_probe`: records how it was called,
//! then prints the fixed answer stored beside it. No network access. Under the
//! name of mpv it only records mpv's own launch arguments.
use std::io::Write;

fn main() {
    let program = std::env::current_exe().expect("own path");
    let directory = program.parent().expect("own directory");
    let log = |name: &str, line: &str| {
        let mut file = std::fs::OpenOptions::new()
            .append(true)
            .create(true)
            .open(directory.join(name))
            .expect("call log");
        file.write_all(line.as_bytes()).expect("call log");
    };
    let args: Vec<String> = std::env::args().skip(1).collect();
    log("args.txt", &format!("{}\n\n", args.join("\n")));
    if let Some(at) = args.iter().position(|arg| arg == "--cookies") {
        let cookies = std::fs::read_to_string(&args[at + 1]).expect("cookie file");
        log("cookies.txt", &cookies);
    }
    let source = args.last().map_or("", String::as_str);
    log("calls.txt", &format!("{source}\n"));
    std::thread::sleep(std::time::Duration::from_millis(300));
    if source.contains("googlevideo.com") {
        eprintln!("ERROR: media addresses are not pages");
        std::process::exit(1);
    }
    print!(
        "{}",
        std::fs::read_to_string(directory.join("answer.json")).expect("stored answer")
    );
}
