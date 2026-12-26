use std::io::Read;

use bytes::Bytes;
use flate2::{Crc, read::GzDecoder};

use super::Metrics;
use crate::{
    pb::{
        ScrapeResponse,
        chunked_scrape_response::ChunkOneOf::{Chunk, Header, Summary},
        scrape_response::ContentOneOf::{self, ContentAsText, ContentAsZipped},
    },
    result::{CHUNK_SIZE, ScrapeResult},
};

const TEXT_FORMAT: &str = "text/plain; version=0.0.4; charset=utf-8";
const PROTOBUF_FORMAT: &str =
    "application/vnd.google.protobuf; proto=io.prometheus.client.MetricFamily; encoding=delimited";

pub(super) fn unzipped(zipped: &[u8]) -> Vec<u8> {
    let mut body = Vec::new();
    GzDecoder::new(zipped).read_to_end(&mut body).unwrap();
    body
}

/// Bytes gzip can't make smaller.
pub(super) fn random_bytes(size: usize) -> Vec<u8> {
    let mut bytes = vec![0; size];
    getrandom::fill(&mut bytes).unwrap();
    bytes
}

fn checksum(bytes: &[u8]) -> i64 {
    let mut crc = Crc::new();
    crc.update(bytes);
    crc.sum().into()
}

/// The response's text as sent, or what its gzipped bytes hold.
pub(super) fn body_of(response: &ScrapeResponse) -> Vec<u8> {
    match response.content_one_of.as_ref().unwrap() {
        ContentAsText(text) => text.clone().into_bytes(),
        ContentAsZipped(zipped) => unzipped(zipped),
    }
}

#[test]
fn small_text_goes_as_text() {
    for body in ["", "up 1\n", &"é".repeat(256)] {
        let response = ScrapeResult::new(Metrics::text(body)).into_response("7", 42);
        let want = ScrapeResponse {
            valid_response: true,
            agent_id: "7".to_owned(),
            scrape_id: 42,
            status_code: 200,
            content_type: TEXT_FORMAT.to_owned(),
            content_one_of: Some(ContentAsText(body.to_owned())),
            ..Default::default()
        };
        assert_eq!(response, want);
    }
}

#[test]
fn other_bodies_go_gzipped() {
    for (name, content_type, body) in [
        ("text over 512 bytes", TEXT_FORMAT, "x".repeat(513).into_bytes()),
        ("a little protobuf", PROTOBUF_FORMAT, vec![3, 10, 1, 97]),
        ("no protobuf at all", PROTOBUF_FORMAT, vec![]),
        // A message's string can't hold it
        ("text that isn't UTF-8", TEXT_FORMAT, b"up{city=\"Z\xfcrich\"} 1\n".to_vec()),
    ] {
        let response = ScrapeResult::new(Metrics::new(content_type, body.clone())).into_response("7", 42);
        assert!(response.zipped && matches!(response.content_one_of, Some(ContentOneOf::ContentAsZipped(_))), "{name}");
        assert_eq!(response.content_type, content_type, "{name}");
        assert_eq!(body_of(&response), body, "{name}");
    }
}

#[test]
fn only_a_body_that_is_large_gzipped_goes_in_chunks() {
    let is_chunked = |body: Vec<u8>| ScrapeResult::new(Metrics::new(TEXT_FORMAT, body)).is_chunked();
    assert!(!is_chunked(vec![b'x'; 1_000_000]));
    assert!(is_chunked(random_bytes(CHUNK_SIZE)));
}

#[test]
fn chunks_carry_the_whole_body_with_the_checksum_of_every_byte_so_far() {
    let body = random_bytes(3 * CHUNK_SIZE + 1000);
    let messages = ScrapeResult::new(Metrics::new(TEXT_FORMAT, body.clone())).into_chunks("7", 42);
    let mut parts: Vec<_> = messages.into_iter().map(|message| message.chunk_one_of.unwrap()).collect();

    let Header(header) = parts.remove(0) else { panic!("the first isn't the header") };
    assert!(header.header_valid_response && header.header_zipped);
    assert_eq!((header.header_agent_id.as_str(), header.header_scrape_id, header.header_status_code), ("7", 42, 200));
    assert_eq!(header.header_content_type, TEXT_FORMAT);

    let Some(Summary(summary)) = parts.pop() else { panic!("the last isn't the summary") };
    let mut sent = Vec::new();
    assert_eq!(parts.len(), 4);
    for (part, count) in parts.into_iter().zip(1..) {
        let Chunk(chunk) = part else { panic!("part {count} isn't a chunk") };
        sent.extend_from_slice(&chunk.chunk_bytes);
        assert!(chunk.chunk_bytes.len() <= CHUNK_SIZE);
        assert_eq!((chunk.chunk_scrape_id, chunk.chunk_count), (42, count));
        assert_eq!(chunk.chunk_byte_count as usize, chunk.chunk_bytes.len());
        assert_eq!(chunk.chunk_checksum, checksum(&sent), "chunk {count}");
    }
    assert_eq!((summary.summary_scrape_id, summary.summary_chunk_count), (42, 4));
    assert_eq!((summary.summary_byte_count as usize, summary.summary_checksum), (sent.len(), checksum(&sent)));
    assert_eq!(unzipped(&sent), body);
}

#[test]
fn a_failure_has_no_body() {
    let response = ScrapeResult::failure(408, "too slow").into_response("7", 42);
    let want = ScrapeResponse {
        agent_id: "7".to_owned(),
        scrape_id: 42,
        status_code: 408,
        failure_reason: "too slow".to_owned(),
        content_one_of: Some(ContentAsText(String::new())),
        ..Default::default()
    };
    assert_eq!(response, want);
}

#[test]
fn metrics_take_any_bytes() {
    let _ = [
        Metrics::new("a/b", Bytes::from_static(b"up 1\n")),
        Metrics::new("a/b", "up 1\n"),
        Metrics::new("a/b", vec![1]),
    ];
}
