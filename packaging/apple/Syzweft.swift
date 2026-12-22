import SwiftUI
import WebKit

#if os(iOS)
@_silgen_name("syzweft_ios_start")
private func startCore(_ state: UnsafePointer<CChar>) -> UnsafePointer<CChar>?
#else
final class AppDelegate: NSObject, NSApplicationDelegate {
    static var service: Process?
    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { true }
    func applicationWillTerminate(_ notification: Notification) {
        if let child = Self.service, child.isRunning { child.terminate() }
    }
}
#endif

@MainActor
final class Messenger: NSObject, ObservableObject, WKNavigationDelegate, WKUIDelegate {
    @Published var failed = false
    @Published var view: WKWebView?
    private var entry: URL?

    func start() {
        guard view == nil else { return }
        do {
            let configuration = WKWebViewConfiguration()
            configuration.websiteDataStore = .nonPersistent()
            configuration.mediaTypesRequiringUserActionForPlayback = []
            #if os(iOS)
            configuration.allowsInlineMediaPlayback = true
            let fm = FileManager.default
            var state = try fm.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                   appropriateFor: nil, create: true)
            var flags = URLResourceValues()
            flags.isExcludedFromBackup = true
            try state.setResourceValues(flags)
            let docs = try fm.url(for: .documentDirectory, in: .userDomainMask,
                                  appropriateFor: nil, create: true)
            let path = String(decoding: try JSONEncoder().encode(docs.path), as: UTF8.self)
            let picker = """
            (() => {
              const attach = window.chooseFile, request = window.api;
              window.chooseFile = (peer, file, kind) => {
                if (file) return attach(peer, file, kind);
                const input = document.createElement('input');
                input.type = 'file';
                input.accept = ({photo:'image/*',video:'video/*',audio:'audio/*'})[kind] || '';
                input.onchange = () => { if(input.files[0]) attach(peer, input.files[0], kind); };
                input.click();
              };
              window.api = async (route, body) => {
                if (route !== '/api/pick') return request(route, body);
                if (!body?.save) throw new Error('Use a desktop device to import an archive.');
                const name = (body.name || 'file').replace(/[^a-zA-Z0-9._ -]/g,'_').slice(-130);
                return {path: \(path) + '/' + crypto.randomUUID() + '-' + name};
              };
            })();
            """
            configuration.userContentController.addUserScript(WKUserScript(
                source: picker, injectionTime: .atDocumentEnd, forMainFrameOnly: true))
            guard let address = state.path.withCString({ startCore($0) }) else { failed = true; return }
            let raw = String(cString: address)
            #else
            let child = Process(), pipe = Pipe()
            child.executableURL = Bundle.main.executableURL?.deletingLastPathComponent()
                .appendingPathComponent("syzweft-desktop")
            child.arguments = ["--native", "--no-open"]
            child.standardOutput = pipe
            try child.run()
            AppDelegate.service = child
            let raw = String(decoding: pipe.fileHandleForReading.availableData, as: UTF8.self)
                .trimmingCharacters(in: .whitespacesAndNewlines).components(separatedBy: " ").last ?? ""
            #endif
            guard let url = URL(string: raw), url.scheme == "http", url.host == "127.0.0.1",
                  url.path.hasPrefix("/open/") else { failed = true; return }
            entry = url
            let web = WKWebView(frame: .zero, configuration: configuration)
            web.navigationDelegate = self
            web.uiDelegate = self
            web.load(URLRequest(url: url))
            view = web
        } catch { failed = true }
    }

    private func openPasskey(_ url: URL?) {
        guard let url, url.scheme == "https", url.host == "syzweft-accounts.syzweft.workers.dev",
              url.port == nil, url.path == "/passkey" else { return }
        #if os(iOS)
        UIApplication.shared.open(url)
        #else
        NSWorkspace.shared.open(url)
        #endif
    }
    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        if action.targetFrame == nil { openPasskey(action.request.url); decisionHandler(.cancel); return }
        decisionHandler(action.request.url == entry ? .allow : .cancel)
    }
    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                 for action: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        openPasskey(action.request.url)
        return nil
    }
    #if os(macOS)
    func webView(_ webView: WKWebView, runOpenPanelWith parameters: WKOpenPanelParameters,
                 initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping ([URL]?) -> Void) {
        let panel = NSOpenPanel()
        panel.allowsMultipleSelection = parameters.allowsMultipleSelection
        panel.begin { result in completionHandler(result == .OK ? panel.urls : nil) }
    }
    #endif
}

#if os(iOS)
struct ChatView: UIViewRepresentable {
    let web: WKWebView
    func makeUIView(context: Context) -> WKWebView { web }
    func updateUIView(_ view: WKWebView, context: Context) {}
}
#else
struct ChatView: NSViewRepresentable {
    let web: WKWebView
    func makeNSView(context: Context) -> WKWebView { web }
    func updateNSView(_ view: WKWebView, context: Context) {}
}
#endif

@main
struct SyzweftApp: App {
    #if os(macOS)
    @NSApplicationDelegateAdaptor(AppDelegate.self) var delegate
    #endif
    @StateObject private var messenger = Messenger()
    var body: some Scene {
        WindowGroup {
            ZStack {
                Color.black.ignoresSafeArea()
                if messenger.failed { Text("Couldn’t start Syzweft. Please reopen the app.") }
                else if let web = messenger.view { ChatView(web: web) }
                else { ProgressView("Opening Syzweft") }
            }
            .preferredColorScheme(.dark)
            .onAppear { messenger.start() }
        }
        #if os(macOS)
        .defaultSize(width: 1180, height: 790)
        .commands { CommandGroup(replacing: .newItem) {} }
        #endif
    }
}
