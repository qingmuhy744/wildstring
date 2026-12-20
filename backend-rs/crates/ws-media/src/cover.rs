use fast_image_resize::{images::Image as FirImage, IntoImageView, Resizer};
use image::codecs::jpeg::JpegEncoder;
use image::{DynamicImage, ImageFormat};
use sha2::{Digest, Sha256};

#[derive(Debug, Clone)]
pub struct CoverResult {
    pub bytes: Vec<u8>,
    pub content_type: String,
    pub etag: String,
}

pub fn encode_resized_cover(raw: &[u8], max_size: u32) -> anyhow::Result<CoverResult> {
    let img = image::load_from_memory(raw)?;
    let (w, h) = (img.width(), img.height());
    let target = if max_size == 0 || (w <= max_size && h <= max_size) {
        img
    } else {
        let scale = max_size as f32 / w.max(h) as f32;
        let nw = ((w as f32 * scale).round() as u32).max(1);
        let nh = ((h as f32 * scale).round() as u32).max(1);
        resize_fast(img, nw, nh)?
    };
    let rgb = target.to_rgb8();
    let mut out = Vec::with_capacity(16 * 1024);
    let mut encoder = JpegEncoder::new_with_quality(&mut out, 85);
    encoder.encode_image(&DynamicImage::ImageRgb8(rgb))?;
    let digest = Sha256::digest(&out);
    let etag = format!("\"{}\"", &hex::encode(digest)[..32]);
    Ok(CoverResult {
        bytes: out,
        content_type: "image/jpeg".to_string(),
        etag,
    })
}

fn resize_fast(img: DynamicImage, dst_w: u32, dst_h: u32) -> anyhow::Result<DynamicImage> {
    let src_rgba = img.to_rgba8();
    let src = DynamicImage::ImageRgba8(src_rgba);
    let pixel_type = src
        .pixel_type()
        .ok_or_else(|| anyhow::anyhow!("unsupported pixel type"))?;
    let mut dst = FirImage::new(dst_w, dst_h, pixel_type);
    let mut resizer = Resizer::new();
    resizer.resize(&src, &mut dst, None)?;
    let buf = image::RgbaImage::from_raw(dst_w, dst_h, dst.into_vec())
        .ok_or_else(|| anyhow::anyhow!("failed to rebuild resized image"))?;
    Ok(DynamicImage::ImageRgba8(buf))
}

pub fn sniff_image_mime(bytes: &[u8]) -> &'static str {
    match image::guess_format(bytes) {
        Ok(ImageFormat::Jpeg) => "image/jpeg",
        Ok(ImageFormat::Png) => "image/png",
        Ok(ImageFormat::WebP) => "image/webp",
        Ok(ImageFormat::Gif) => "image/gif",
        Ok(ImageFormat::Bmp) => "image/bmp",
        _ => "application/octet-stream",
    }
}
