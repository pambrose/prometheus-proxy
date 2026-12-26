//! How a scrape went, and the messages that tell the proxy.

use std::io::Write;

use bytes::Bytes;
use flate2::{Compression, Crc, write::GzEncoder};

use crate::{
    Metrics,
    pb::{
        ChunkData, ChunkedScrapeResponse, HeaderData, ScrapeResponse, SummaryData, chunked_scrape_response::ChunkOneOf,
        scrape_response::ContentOneOf,
    },
    scrape::is_protobuf,
};

/// The largest text body that goes as it is; gzip saves little on a smaller one.
const MAX_PLAIN_SIZE: usize = 512;
/// The gzipped size from which a body goes in chunks, and the most of it a chunk holds.
pub(crate) const CHUNK_SIZE: usize = 32 * 1024;

/// How a scrape went: the body its source gave, as it goes to the proxy, or why there is none.
pub(crate) struct ScrapeResult {
    status: u16,
    content_type: String,
    /// `""` for a scrape that worked.
    failure_reason: String,
    url: &'static str,
    body: ContentOneOf,
}

impl ScrapeResult {
    pub(crate) fn new(metrics: Metrics) -> Self {
        let Metrics { content_type, body } = metrics;
        let is_small = body.len() <= MAX_PLAIN_SIZE && !is_protobuf(&content_type);
        // A message's string holds only UTF-8
        let text = if is_small { String::from_utf8(body).map_err(|error| error.into_bytes()) } else { Err(body) };
        let body = text.map_or_else(|body| ContentOneOf::ContentAsZipped(zip(&body)), ContentOneOf::ContentAsText);
        Self { status: 200, content_type, failure_reason: String::new(), url: "", body }
    }

    /// The result of a scrape that got no body. The proxy logs `reason`, and shows it on its dashboard.
    pub(crate) fn failure(status: u16, reason: &str) -> Self {
        let body = ContentOneOf::ContentAsText(String::new());
        Self { status, content_type: String::new(), failure_reason: reason.to_owned(), url: "", body }
    }

    pub(crate) fn with_url(self, url: &'static str) -> Self {
        Self { url, ..self }
    }

    /// Whether the result goes in chunks, not in one message.
    pub(crate) fn is_chunked(&self) -> bool {
        matches!(&self.body, ContentOneOf::ContentAsZipped(zipped) if zipped.len() >= CHUNK_SIZE)
    }

    /// The message that carries the whole result.
    pub(crate) fn into_response(self, agent_id: &str, scrape_id: i64) -> ScrapeResponse {
        ScrapeResponse {
            valid_response: self.failure_reason.is_empty(),
            agent_id: agent_id.to_owned(),
            scrape_id,
            status_code: self.status.into(),
            failure_reason: self.failure_reason,
            url: self.url.to_owned(),
            content_type: self.content_type,
            zipped: matches!(self.body, ContentOneOf::ContentAsZipped(_)),
            content_one_of: Some(self.body),
            ..Default::default()
        }
    }

    /// The messages that carry the result in parts: a header, the gzipped bytes, and a summary. Each part has the checksum
    /// of every byte so far, not of the part alone.
    pub(crate) fn into_chunks(self, agent_id: &str, scrape_id: i64) -> Vec<ChunkedScrapeResponse> {
        let zipped = match self.body {
            ContentOneOf::ContentAsZipped(zipped) => zipped,
            ContentOneOf::ContentAsText(text) => zip(text.as_bytes()),
        };
        let header = HeaderData {
            header_valid_response: true, // A failure has no body to send in chunks
            header_agent_id: agent_id.to_owned(),
            header_scrape_id: scrape_id,
            header_status_code: self.status.into(),
            header_url: self.url.to_owned(),
            header_content_type: self.content_type,
            header_zipped: true,
            ..Default::default()
        };
        let mut parts = vec![ChunkOneOf::Header(header)];
        let mut checksum = Crc::new();
        let mut count = 0;
        for start in (0..zipped.len()).step_by(CHUNK_SIZE) {
            let chunk = zipped.slice(start..zipped.len().min(start + CHUNK_SIZE));
            checksum.update(&chunk);
            count += 1;
            parts.push(ChunkOneOf::Chunk(ChunkData {
                chunk_scrape_id: scrape_id,
                chunk_count: count,
                chunk_byte_count: size(&chunk),
                chunk_checksum: checksum.sum().into(),
                chunk_bytes: chunk,
            }));
        }
        parts.push(ChunkOneOf::Summary(SummaryData {
            summary_scrape_id: scrape_id,
            summary_chunk_count: count,
            summary_byte_count: size(&zipped),
            summary_checksum: checksum.sum().into(),
        }));
        parts.into_iter().map(|part| ChunkedScrapeResponse { chunk_one_of: Some(part), ..Default::default() }).collect()
    }
}

/// The size of a body, or of a part of one, as a message counts it.
fn size(bytes: &Bytes) -> i32 {
    bytes.len().try_into().expect("a body is at most 10 MiB")
}

fn zip(body: &[u8]) -> Bytes {
    let mut encoder = GzEncoder::new(Vec::with_capacity(body.len() / 4), Compression::default());
    encoder.write_all(body).and_then(|()| encoder.finish()).expect("a Vec takes every write").into()
}
