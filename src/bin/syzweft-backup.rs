#[cfg(any(target_os = "linux", target_os = "android"))]
#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let dir = std::env::args_os()
        .nth(1)
        .ok_or_else(|| anyhow::anyhow!("usage: syzweft-backup PRIVATE_STORAGE_DIRECTORY"))?;
    syzweft::chat::migration::account::serve(
        dir.into(),
        std::env::args().nth(2).as_deref() == Some("--direct"),
    )
    .await
}
#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn main() {
    eprintln!("Use a Linux backup host");
}
