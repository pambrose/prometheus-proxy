//! Generates the agent's protobuf messages, and the calls that carry them, from the repository's proxy_service.proto,
//! into the directory given: `protogen <directory>`. `make rust-proto` runs it with the protoc the Makefile pins, in
//! `PROTOC`, and `make rust-check` fails when its output isn't what's checked in, so the crate's users need no protoc.
//!
//! The proto has no package, which changes nothing here: Rust's messages register nowhere, as Go's do.

use std::{env, error::Error, fs, path::Path};

const PROTO_DIR: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/../../../src/main/proto");

fn main() -> Result<(), Box<dyn Error>> {
    let out = env::args().nth(1).ok_or("usage: protogen <directory>")?;
    let out = Path::new(&out);
    fs::create_dir_all(out)?;
    tonic_prost_build::configure()
        .out_dir(out)
        // A chunk is then a slice of the body, not a copy
        .bytes(".")
        // Only the tests' stand-in for a proxy serves the calls
        .server_mod_attribute(".", "#[cfg(test)]")
        .build_transport(false)
        .emit_rerun_if_changed(false)
        .compile_protos(&["proxy_service.proto"], &[PROTO_DIR])?;
    // prost names the file of a proto with no package so
    let generated = out.join("_.rs");
    let code = fs::read_to_string(&generated)?;
    fs::write(out.join("proxy_service.rs"), without_docs(&code))?;
    Ok(fs::remove_file(generated)?)
}

/// The code without the proto's comments, so an edit of one isn't a change to the crate. prost can leave them out too,
/// but for those of an enum's values.
fn without_docs(code: &str) -> String {
    code.lines().filter(|line| !line.trim_start().starts_with("///")).flat_map(|line| [line, "\n"]).collect()
}
