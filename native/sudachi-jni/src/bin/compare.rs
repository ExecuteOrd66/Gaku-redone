//! Host-side check of the tokenize + merge logic used on Android.
//!
//! Usage: sudachi-compare <system_small.dic> [--mode B] [--encoded] [sentences…]
//! Without sentences, reads one per line from stdin. Default output: raw Sudachi and merged segmentation per sentence.
//! `--encoded` prints the exact record string the JNI layer returns (one line per sentence) for tools/compare_parsers.py.

use std::io::BufRead;
use std::path::PathBuf;
use std::time::Instant;

fn main() {
    let mut args = std::env::args().skip(1);
    let dic = PathBuf::from(args.next().expect("usage: sudachi-compare <dic> [--mode B] [--encoded] [sentences…]"));
    let mut mode = 'B';
    let mut encoded = false;
    let mut sentences = Vec::new();
    while let Some(a) = args.next() {
        match a.as_str() {
            "--mode" => mode = args.next().and_then(|m| m.chars().next()).unwrap_or('B'),
            "--encoded" => encoded = true,
            _ => sentences.push(a),
        }
    }
    if sentences.is_empty() {
        sentences = std::io::stdin().lock().lines().map_while(Result::ok).filter(|l| !l.trim().is_empty()).collect();
    }
    let t0 = Instant::now();
    let engine = gaku_sudachi::Engine::open(None, None, dic).unwrap_or_else(|e| panic!("{e}"));
    eprintln!("dictionary loaded in {} ms", t0.elapsed().as_millis());
    for s in &sentences {
        let t = Instant::now();
        let raw = engine.tokenize(s, mode).expect("tokenize");
        let merged = gaku_sudachi::merge(raw.clone());
        let us = t.elapsed().as_micros();
        if encoded {
            println!("{}", gaku_sudachi::encode(&merged).replace('\n', "\\n"));
            continue;
        }
        println!("{s}  ({us} µs)");
        println!("  raw   : {}", raw.iter().map(|t| t.surface.as_str()).collect::<Vec<_>>().join(" | "));
        println!(
            "  merged: {}",
            merged.iter().map(|t| if t.surface == t.dict_form { t.surface.clone() } else { format!("{}〈{}〉", t.surface, t.dict_form) })
                .collect::<Vec<_>>().join(" | ")
        );
    }
}
