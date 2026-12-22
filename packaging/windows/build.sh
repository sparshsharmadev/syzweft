#!/bin/bash
set -eu
dotnet publish packaging/windows/Syzweft.csproj -c Release -r win-x64 --self-contained true -o stage/Syzweft
cp native/syzweft-desktop.exe LICENSE ui/Inter-OFL.txt stage/Syzweft/
mkdir -p artifacts
cd stage
7z a ../artifacts/Syzweft-0.39-Preview-Windows-x64.zip Syzweft
