pub mod cover;
pub mod ffmpeg;
pub mod fs;
pub mod tags;

pub use cover::{encode_resized_cover, CoverResult};
pub use tags::{read_audio_metadata, AudioMetadata, EmbeddedCover};
