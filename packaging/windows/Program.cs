using System.Diagnostics;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace Syzweft;

internal static class Program
{
    [STAThread]
    static void Main()
    {
        using var gate = new Mutex(true, @"Local\SyzweftMessenger", out bool first);
        ApplicationConfiguration.Initialize();
        if (!first) { MessageBox.Show("Syzweft is already running.", "Syzweft"); return; }
        Application.Run(new Messenger());
    }
}

sealed class Messenger : Form
{
    readonly WebView2 view = new() { Dock = DockStyle.Fill, DefaultBackgroundColor = Color.Black };
    Process? service;

    public Messenger()
    {
        Text = "Syzweft";
        Icon = System.Drawing.Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        BackColor = Color.Black;
        Size = new Size(1180, 790);
        MinimumSize = new Size(420, 550);
        StartPosition = FormStartPosition.CenterScreen;
        Controls.Add(view);
        Shown += Start;
        FormClosed += (_, _) => {
            if (service is { HasExited: false }) service.Kill(entireProcessTree: true);
            service?.Dispose();
        };
    }

    async void Start(object? sender, EventArgs args)
    {
        try {
            var dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Syzweft");
            Directory.CreateDirectory(dir);
            service = Process.Start(new ProcessStartInfo(Path.Combine(AppContext.BaseDirectory, "syzweft-desktop.exe")) {
                UseShellExecute = false, RedirectStandardOutput = true, CreateNoWindow = true,
                ArgumentList = { "--native", "--no-open", "--state", dir }
            }) ?? throw new InvalidOperationException();
            using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(20));
            var line = await service.StandardOutput.ReadLineAsync(deadline.Token);
            var start = new Uri(line!.Split(' ').Last());
            if (start.Scheme != "http" || start.Host != "127.0.0.1" || !start.AbsolutePath.StartsWith("/open/"))
                throw new InvalidOperationException();
            var env = await CoreWebView2Environment.CreateAsync(null, Path.Combine(dir, "WebView"));
            await view.EnsureCoreWebView2Async(env);
            var web = view.CoreWebView2;
            web.Settings.IsPasswordAutosaveEnabled = false;
            web.Settings.AreDevToolsEnabled = false;
            web.Settings.AreHostObjectsAllowed = false;
            web.Settings.IsWebMessageEnabled = false;
            web.NavigationStarting += (_, e) => {
                if (!Uri.TryCreate(e.Uri, UriKind.Absolute, out var dest) || dest.GetLeftPart(UriPartial.Path) != start.GetLeftPart(UriPartial.Path))
                    e.Cancel = true;
            };
            web.NewWindowRequested += (_, e) => {
                e.Handled = true;
                if (Uri.TryCreate(e.Uri, UriKind.Absolute, out var dest) &&
                    dest.GetLeftPart(UriPartial.Path) == "https://syzweft-accounts.syzweft.workers.dev/passkey") {
                    Process.Start(new ProcessStartInfo(dest.AbsoluteUri) { UseShellExecute = true });
                }
            };
            web.Navigate(start.AbsoluteUri);
        } catch (Exception) {
            if (!IsDisposed) {
                MessageBox.Show("Check that the app is fully extracted and Microsoft Edge WebView2 Runtime is installed.", "Could not open Syzweft");
                Close();
            }
        }
    }
}
