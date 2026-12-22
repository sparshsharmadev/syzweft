#!/bin/bash
set -eu
# nix 0.26.4 gates Apple's kernel extension sockets on both OSes, but
# libc exposes these APIs only on macOS. Patch a build-local copy only.
cargo +stable fetch --locked --target "$TARGET"
python3 - <<'PY'
import os, pathlib, shutil
home = pathlib.Path(os.environ.get("CARGO_HOME", pathlib.Path.home()/".cargo"))
src, = (home/"registry/src").glob("index.crates.io-*/nix-0.26.4")
dest = pathlib.Path("target/ios-nix")
shutil.copytree(src,dest,dirs_exist_ok=True)
for name in ("addr.rs","mod.rs"):
    path = dest/"src/sys/socket"/name
    path.write_text(path.read_text().replace('any(target_os = "ios", target_os = "macos")','target_os = "macos"'))
PY
# Cargo rewrites the lock entry for the local copy, so restore after use.
cp Cargo.lock target/ios-Cargo.lock
trap 'cp target/ios-Cargo.lock Cargo.lock' EXIT
RUSTFLAGS="--cap-lints warn" cargo +stable rustc --offline --config 'patch.crates-io.nix.path="target/ios-nix"' --lib --crate-type staticlib --target "$TARGET"
