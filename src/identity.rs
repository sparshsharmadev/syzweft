use std::{
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    path::Path,
};

use age::{Decryptor, secrecy::SecretString};
use anyhow::{Context, Result, bail, ensure};
use iroh::SecretKey;
use tempfile::NamedTempFile;
use zeroize::Zeroizing;

use crate::vault;

const FILE_NAME: &str = "device.key";
const KEY_LEN: usize = 32;
const MAX_KEY_FILE: usize = 4096;
const MARKER: &[u8] = b"syzweft-device-key-v1";
const AGE_SIGNATURE: &[u8] = b"age-encryption.org/v1\n";

pub fn load(state: &Path, from_stdin: bool) -> Result<SecretKey> {
    load_with(state, |creating| {
        let prompt = if creating {
            "New device key"
        } else {
            "Device key"
        };
        vault::read_passphrase(from_stdin, creating, prompt)
    })
}

pub fn load_with(
    state: &Path,
    passphrase: impl FnOnce(bool) -> Result<SecretString>,
) -> Result<SecretKey> {
    let _lock = lock_state(state)?;
    let path = state.join(FILE_NAME);
    if let Some(encoded) = read_key(&path)? {
        ensure!(
            !is_legacy(&encoded),
            "device key is plaintext; run protect-key with this state directory first"
        );
        return unlock(&encoded, passphrase(false)?);
    }

    let passphrase = passphrase(true)?;
    let key = SecretKey::generate();
    install(state, &key, passphrase)?;
    Ok(key)
}

pub fn install(state: &Path, key: &SecretKey, passphrase: SecretString) -> Result<()> {
    seal(state, key, passphrase)?
        .persist_noclobber(state.join(FILE_NAME))
        .context("publish encrypted device key")?;
    Ok(())
}

pub fn protect(state: &Path, from_stdin: bool) -> Result<SecretKey> {
    let passphrase = vault::read_passphrase(from_stdin, true, "New device key")?;
    protect_with(state, passphrase)
}

pub fn protect_with(state: &Path, passphrase: SecretString) -> Result<SecretKey> {
    let _lock = lock_state(state)?;
    let path = state.join(FILE_NAME);
    let original = read_key(&path)?.context("no device key exists to protect; run id first")?;
    ensure!(
        is_legacy(&original),
        "protect-key expects an existing plaintext key"
    );
    let raw = Zeroizing::new(<[u8; KEY_LEN]>::try_from(original.as_slice())?);
    let key = SecretKey::from_bytes(&raw);
    let staged = seal(state, &key, passphrase.clone())?;
    let encrypted = read_key(staged.path())?.context("read staged encrypted key")?;
    let verified = unlock(&encrypted, passphrase)?;
    ensure!(
        verified.public() == key.public(),
        "encrypted key changed the device ID"
    );
    staged
        .persist(&path)
        .context("replace plaintext device key")?;
    Ok(key)
}

fn is_legacy(bytes: &[u8]) -> bool {
    bytes.len() == KEY_LEN && !bytes.starts_with(AGE_SIGNATURE)
}

fn seal(state: &Path, key: &SecretKey, passphrase: SecretString) -> Result<NamedTempFile> {
    let mut staged = NamedTempFile::new_in(state)?;
    let mut writer = vault::passphrase_encryptor(passphrase)?.wrap_output(&mut staged)?;
    let raw = Zeroizing::new(key.to_bytes());
    writer.write_all(MARKER)?;
    writer.write_all(raw.as_ref())?;
    writer.finish()?;
    staged.as_file().sync_all()?;
    Ok(staged)
}

fn unlock(encoded: &[u8], passphrase: SecretString) -> Result<SecretKey> {
    let decryptor = Decryptor::new(encoded).context("read encrypted device key")?;
    ensure!(
        decryptor.is_scrypt(),
        "device key must use passphrase encryption"
    );
    let identity = vault::passphrase_identity(passphrase);
    let mut reader = decryptor
        .decrypt(std::iter::once(&identity as &dyn age::Identity))
        .context("unlock device key; check the device passphrase")?;
    let mut marker = [0; MARKER.len()];
    reader.read_exact(&mut marker)?;
    ensure!(marker == MARKER, "invalid Syzweft device key marker");
    let mut raw = Zeroizing::new([0; KEY_LEN]);
    reader.read_exact(raw.as_mut())?;
    ensure!(
        reader.read(&mut [0; 1])? == 0,
        "unexpected trailing device key data"
    );
    Ok(SecretKey::from_bytes(&raw))
}

fn read_key(path: &Path) -> Result<Option<Zeroizing<Vec<u8>>>> {
    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let file = match options.open(path) {
        Ok(file) => file,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(error).context("open device key"),
    };
    ensure!(
        file.metadata()?.is_file(),
        "device key must be a regular file"
    );
    let mut bytes = Zeroizing::new(Vec::new());
    file.take((MAX_KEY_FILE + 1) as u64)
        .read_to_end(&mut bytes)?;
    ensure!(bytes.len() <= MAX_KEY_FILE, "device key file is too large");
    Ok(Some(bytes))
}

fn lock_state(state: &Path) -> Result<File> {
    fs::create_dir_all(state)?;
    let mut options = OpenOptions::new();
    options.create(true).truncate(false).read(true).write(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let lock = options
        .open(state.join("device.key.lock"))
        .context("open device key lock")?;
    if !lock.metadata()?.is_file() {
        bail!("device key lock must be a regular file");
    }
    lock.try_lock()
        .context("device key is in use; retry when the other unlock finishes")?;
    Ok(lock)
}
