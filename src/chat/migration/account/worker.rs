// Hosted accounts recover the messaging identity and an encrypted profile. No snapshot protocol.
use super::*;

pub(super) fn hosted(server: &str) -> bool {
    server.starts_with("https://")
}

pub(super) fn validate(server: &str) -> Result<()> {
    let url = reqwest::Url::parse(server)?;
    let host = url.host_str().context("Missing account host")?;
    ensure!(
        host.ends_with(".workers.dev") && server == format!("https://{host}"),
        "Configure the HTTPS workers.dev origin without a path"
    );
    Ok(())
}

pub(in crate::chat) fn client(server: &str, name: &str, token: Option<&str>) -> Result<reqwest::Client> {
    validate(server)?;
    let roots = rustls::RootCertStore::from_iter(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    let tls = rustls::ClientConfig::builder_with_provider(iroh::tls::default_provider())
        .with_safe_default_protocol_versions()?
        .with_root_certificates(roots)
        .with_no_client_auth();
    use reqwest::header::{AUTHORIZATION, HeaderMap, HeaderValue};
    let mut headers = HeaderMap::new();
    if let Some(token) = token {
        let mut proof = HeaderValue::from_str(&format!("Bearer {}", token))?;
        proof.set_sensitive(true);
        headers.insert(AUTHORIZATION, proof);
    }
    let handle = hash(format!("syzweft/handle/1/{}/{}", server, name).as_bytes());
    headers.insert("x-account", HeaderValue::from_str(&handle)?);
    let client = reqwest::Client::builder()
        .https_only(true)
        .tls_backend_preconfigured(tls)
        .redirect(reqwest::redirect::Policy::none())
        .default_headers(headers)
        .connect_timeout(Duration::from_secs(12))
        .timeout(Duration::from_secs(30))
        .build()?;
    Ok(client)
}

fn open_identity(key: &[u8; 32], sealed: &[u8]) -> Result<SecretKey> {
    ensure!(sealed.len() == 72, "Invalid account identity");
    let raw = Zeroizing::new(decrypt(key, sealed).context("Could not unlock account identity")?);
    Ok(SecretKey::from_bytes(raw.as_slice().try_into()?))
}

pub(super) async fn authenticate(c: &Credentials, signup: Option<&SecretKey>, code: &str) -> Result<SecretKey> {
    let code = code.trim();
    ensure!(code.is_empty() || is_hex_id(code), "Paste the full passkey code from your browser.");
    let client = client(&c.server, &c.name, Some(&c.proof))?;
    let (op, data) = if let Some(key) = signup {
        (
            "create",
            encrypt(&c.key, Zeroizing::new(key.to_bytes()).as_ref())?,
        )
    } else {
        ("login", vec![])
    };
    let mut res = client
        .post(format!("{}/v1/{op}", c.server))
        .header("Content-Type", "application/octet-stream")
        .header("X-Passkey", code)
        .body(data)
        .send()
        .await?;
    match res.status().as_u16() {
        200 => (),
        401 if op == "create" => {
            bail!("Couldn't create account. Try a different username or sign in.")
        }
        401 => bail!("Check your username and password."),
        428 => bail!("Use your passkey and paste a fresh code to continue."),
        409 if op == "create" => bail!("This account exists. Sign in instead."),
        429 if op == "create" => {
            let seconds = res.headers().get("Retry-After").and_then(|h| h.to_str().ok())
                .and_then(|s| s.parse::<u64>().ok()).unwrap_or(60);
            bail!("Signup limit reached on this network. Try again in {} min.", seconds.div_ceil(60));
        }
        429 => bail!("Too many attempts. Try again in a minute."),
        _ => bail!("Account service unavailable. Please try again later."),
    }
    let mut out = Vec::new();
    while let Some(chunk) = res.chunk().await? {
        ensure!(chunk.len() <= 72 - out.len(), "Oversized account response");
        out.extend_from_slice(&chunk);
    }
    let key = open_identity(&c.key, &out)?;
    if let Some(expected) = signup {
        ensure!(
            expected.public() == key.public(),
            "Account identity mismatch"
        );
    }
    Ok(key)
}

// Only the owner has the write capability. Never persist the login proof.
fn material(key: &SecretKey, purpose: &[u8]) -> Zeroizing<[u8; 32]> {
    let mut digest = Sha256::new();
    digest.update(purpose);
    digest.update(key.to_bytes());
    Zeroizing::new(digest.finalize().into())
}
pub(in crate::chat) fn writer(key: &SecretKey) -> Zeroizing<String> {
    Zeroizing::new(base16ct::lower::encode_string(&*material(
        key,
        b"syzweft/profile/write/1",
    )))
}
fn seal(key: &SecretKey, profile: &UserProfile, listed: bool) -> Result<Vec<u8>> {
    let data = Zeroizing::new(serde_json::to_vec(&(profile, listed))?);
    encrypt(&material(key, b"syzweft/profile/content/1"), &data)
}
fn open_profile(key: &SecretKey, body: &[u8]) -> Result<(UserProfile, bool)> {
    let raw = Zeroizing::new(decrypt(&material(key, b"syzweft/profile/content/1"), body)?);
    let (mut p, listed): (UserProfile, bool) = serde_json::from_slice(&raw)?;
    p.name = checked_label(&p.name)?.unwrap_or_default();
    p.bio = checked_bio(&p.bio)?;
    p.avatar = checked_avatar(p.avatar)?;
    ensure!(
        p.revision > 0 && p.revision < (1 << 53),
        "Invalid profile version"
    );
    Ok((p, listed))
}
pub(super) async fn restore_profile(
    c: &Credentials,
    key: &SecretKey,
) -> Result<Option<(UserProfile, bool)>> {
    let mut res = client(&c.server, &c.name, Some(&c.proof))?
        .post(format!("{}/v1/profile", c.server))
        .header("X-Writer", hash(writer(key).as_bytes()))
        .body(Vec::new())
        .send()
        .await?;
    ensure!(
        res.status().as_u16() == 200,
        "Could not load your profile. Please try again."
    );
    let mut data = Vec::new();
    while let Some(chunk) = res.chunk().await? {
        ensure!(chunk.len() <= 40960 - data.len(), "Oversized profile");
        data.extend_from_slice(&chunk);
    }
    if data.is_empty() {
        return Ok(None);
    }
    Ok(Some(open_profile(key, &data)?))
}
pub(super) async fn upload(
    c: &Credentials,
    key: &SecretKey,
    p: &UserProfile,
    listed: bool,
) -> Result<()> {
    let mut req = client(&c.server, &c.name, Some(&writer(key)))?
        .post(format!("{}/v1/save", c.server))
        .header("X-Revision", p.revision.to_string());
    if listed {
        req = req.header("X-Endpoint", key.public().to_string());
    }
    let res = req.body(seal(key, p, listed)?).send().await?;
    ensure!(res.status().as_u16() == 200, "Profile upload pending");
    Ok(())
}
pub(in crate::chat) async fn lookup(input: &str) -> Result<Invite> {
    let name = input.trim().trim_start_matches('@').to_ascii_lowercase();
    username(&name)?;
    let origin = service();
    let mut res = client(&origin, &name, None)?
        .post(format!("{origin}/v1/find"))
        .body(Vec::new())
        .send()
        .await?;
    match res.status().as_u16() {
        200 => (),
        404 => bail!("Username not found or discovery is off. Ask for an invite instead."),
        429 => bail!("Too many searches. Try again in a minute."),
        _ => bail!("Username search is temporarily unavailable."),
    }
    let mut id = Vec::new();
    while let Some(chunk) = res.chunk().await? {
        ensure!(chunk.len() <= 64 - id.len(), "Invalid directory response");
        id.extend_from_slice(&chunk);
    }
    let peer = std::str::from_utf8(&id)?.parse()?;
    Ok(Invite {
        version: 1,
        address: EndpointAddr::new(peer),
        code: format!("@{name}"),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn worker_origin_and_identity_boundary() -> Result<()> {
        validate("https://syzweft-accounts.example.workers.dev")?;
        for bad in [
            "http://app.example.workers.dev",
            "https://other.invalid",
            "https://app.example.workers.dev/path",
            "https://a@b.workers.dev",
        ] {
            assert!(validate(bad).is_err());
        }
        let identity = SecretKey::generate();
        let sealed = encrypt(&[1; 32], &identity.to_bytes())?;
        assert_eq!(sealed.len(), 72);
        assert_eq!(
            open_identity(&[1; 32], &sealed)?.public(),
            identity.public()
        );
        assert!(open_identity(&[2; 32], &sealed).is_err());
        assert!(open_identity(&[1; 32], &sealed[..71]).is_err());
        Ok(())
    }
}
