import pathlib
import plistlib
import sys

_, root, platform, label = sys.argv
info = dict(
    CFBundleExecutable="Syzweft", CFBundleName="Syzweft", CFBundlePackageType="APPL",
    CFBundleShortVersionString="0.39.0", CFBundleVersion="39",
    NSLocalNetworkUsageDescription="Connect to nearby devices for private chats and transfers.",
    NSCameraUsageDescription="Use your camera for video calls.",
    NSMicrophoneUsageDescription="Use your microphone for calls and voice messages.",
    NSAppTransportSecurity=dict(NSAllowsLocalNetworking=True),
)
if platform == "iOS":
    info.update(CFBundleIdentifier="dev.syzweft.ios", MinimumOSVersion="17.0",
                UIFileSharingEnabled=True, LSSupportsOpeningDocumentsInPlace=True,
                CFBundleSupportedPlatforms=["iPhoneSimulator" if "Simulator" in label else "iPhoneOS"],
                UIDeviceFamily=[1], UILaunchScreen={}, LSRequiresIPhoneOS=True,
                NSPhotoLibraryUsageDescription="Select photos and videos to share.",
                CFBundleIcons=dict(CFBundlePrimaryIcon=dict(CFBundleIconFiles=["Icon"])))
else:
    info.update(CFBundleIdentifier="dev.syzweft.desktop", LSMinimumSystemVersion="14.0",
                CFBundleIconFile="Icon.icns")
with (pathlib.Path(root)/"Info.plist").open("wb") as output:
    plistlib.dump(info, output)
