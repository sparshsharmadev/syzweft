"""GTK fallback for Linux desktops with PyGObject."""
import sys
import gi

gi.require_version("Gtk", "3.0")
from gi.repository import Gtk

if not Gtk.init_check(None)[0]:
    raise SystemExit(2)
save = sys.argv[1] == "save"
dialog = Gtk.FileChooserNative.new(
    "Save file" if save else "Choose a file", None,
    Gtk.FileChooserAction.SAVE if save else Gtk.FileChooserAction.OPEN,
    "Save" if save else "Choose", "Cancel",
)
if save:
    dialog.set_do_overwrite_confirmation(True)
    if sys.argv[2]:
        dialog.set_current_name(sys.argv[2])
elif len(sys.argv) > 4 and sys.argv[4]:
    for label, patterns in [(sys.argv[3], sys.argv[4]), ("All files", "*")]:
        category = Gtk.FileFilter()
        category.set_name(label)
        for pattern in patterns.split():
            category.add_pattern(pattern)
        dialog.add_filter(category)
if dialog.run() == Gtk.ResponseType.ACCEPT:
    name = dialog.get_filename()
    if name:
        sys.stdout.write(name)
dialog.destroy()
