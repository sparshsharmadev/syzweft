use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use qrcode::{Color, QrCode};
use serde_json::{Value, json};

use super::{Invite, MAX_FRAME, is_hex_id};

const LINK_PREFIX: &str = "syzweft://invite/";

pub(super) fn parse(input: &str) -> Result<Invite> {
    let input = input.trim();
    let invite: Invite = if let Some(encoded) = input.strip_prefix(LINK_PREFIX) {
        ensure!(
            encoded.len() <= (MAX_FRAME * 4).div_ceil(3),
            "chat invite is too large"
        );
        let bytes = URL_SAFE_NO_PAD
            .decode(encoded)
            .context("invalid Syzweft invite link")?;
        serde_json::from_slice(&bytes).context("invalid Syzweft invite link")?
    } else {
        ensure!(input.len() <= MAX_FRAME, "chat invite is too large");
        serde_json::from_str(input).context("enter a Syzweft chat invite or link")?
    };
    ensure!(
        invite.version == 1 && is_hex_id(&invite.code),
        "unsupported chat invite"
    );
    Ok(invite)
}

pub(super) fn share(invite: &str) -> Value {
    let link = format!("{LINK_PREFIX}{}", URL_SAFE_NO_PAD.encode(invite));
    share_link(link)
}

pub(super) fn share_link(link: String) -> Value {
    let qr = QrCode::new(link.as_bytes()).ok().map(|code| {
        let width = code.width();
        let modules: String = code
            .into_colors()
            .into_iter()
            .map(|color| if color == Color::Dark { '1' } else { '0' })
            .collect();
        json!({ "width": width, "modules": modules })
    });
    json!({ "link": link, "qr": qr })
}

pub(crate) fn scan(width: usize, height: usize, luma: &[u8]) -> Option<String> {
    scan_link(width, height, luma, |link| {
        super::companion::is_ticket(link) || (link.starts_with(LINK_PREFIX) && parse(link).is_ok())
    })
}

pub(super) fn scan_link(
    width: usize,
    height: usize,
    luma: &[u8],
    accepts: impl Fn(&str) -> bool,
) -> Option<String> {
    let size = width.checked_mul(height)?;
    if width == 0 || height == 0 || size > 1920 * 1080 {
        return None;
    }
    quircs::Quirc::default()
        .identify(width, height, luma.get(..size)?)
        .flatten()
        .filter_map(|code| code.decode().ok())
        .filter_map(|code| String::from_utf8(code.payload).ok())
        .find(|link| accepts(link))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn invite_qr_decodes_to_the_same_single_use_link() -> Result<()> {
        let raw = serde_json::to_string(&Invite {
            version: 1,
            address: iroh::EndpointAddr::new(iroh::SecretKey::generate().public()),
            code: "0123456789abcdef0123456789abcdef".into(),
        })?;
        let share = share(&raw);
        let link = share["link"].as_str().unwrap();
        let qr = &share["qr"];
        let width = qr["width"].as_u64().unwrap() as usize;
        let modules = qr["modules"].as_str().unwrap().as_bytes();
        let scale = 5;
        let side = (width + 8) * scale;
        let mut luma = vec![255; side * side];
        for (index, _) in modules
            .iter()
            .enumerate()
            .filter(|(_, cell)| **cell == b'1')
        {
            let left = (index % width + 4) * scale;
            let top = (index / width + 4) * scale;
            for y in top..top + scale {
                luma[y * side + left..y * side + left + scale].fill(0);
            }
        }
        assert_eq!(scan(side, side, &luma).as_deref(), Some(link));
        assert_eq!(serde_json::to_string(&parse(link)?)?, raw);
        assert!(parse(&format!("{link}?extra")).is_err());
        assert!(scan(2000, 2000, &[]).is_none());
        Ok(())
    }
}
