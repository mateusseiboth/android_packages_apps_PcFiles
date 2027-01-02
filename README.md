# PcFiles ("Files")

File manager for LineageOS for PCs (`lineage_pc_x86_64`). Kotlin + Jetpack Compose + Material 3 (wallpaper
colors), package `org.lineageos.pcfiles`, a privileged platform-signed app in `system_ext`. It replaces
DocumentsUI as the "Files" of the launcher and the taskbar; DocumentsUI stays the system file picker
(`OPEN_DOCUMENT`, `CREATE_DOCUMENT`, `OPEN_DOCUMENT_TREE`) and keeps its quick viewer (PcViewer).

| Part | Where | What |
|---|---|---|
| `PcFiles` | `src/`, `res/`, `etc/` | the Compose app (`android_app`, `platform_apis`, `certificate: "platform"`, `privileged`) |
| `PcFilesCore` | `core/` | the file manager's logic in plain Kotlin (no Android), tested on the host |
| `PcFilesCoreTests` | `core/tests/` | JUnit tests of the core (`java_test_host`) |

GNOME Files (Nautilus) was the reference for behavior and layout. No code, icons or other assets were taken
from it; the launcher icon is our own vector and the UI icons come from the Material icons library in the tree.

## Screenshots

Taken in QEMU/KVM at 1920x1080 from the live ISO.

![Files on the home folder.](docs/screenshots/15-files.png)

Files on the home folder, with the sidebar and the path bar.

![Tabs.](docs/screenshots/16-files-tabs.png)

Tabs: Ctrl+T opens one, the plus button too.

## What it does

- **Window**: sidebar, header bar, tabs and the folder view. Any number of windows: "New window" in the
  taskbar and the window menu opens another one (`PROPERTY_SUPPORTS_MULTI_INSTANCE_SYSTEM_UI`), Ctrl+N too
  (`NewWindowActivity`). Each window has its own tabs and history; only the first one of the process restores
  and saves the tabs of the last session. A folder another app asks for opens in the window that shows it
  (`documentLaunchMode="intoExisting"`), or in a new window. The window opens at 1100x720 dp in desktop mode.
- **Tabs**: Ctrl+T (opens Home), Ctrl+W (the last tab closes the window), Ctrl+Shift+T reopens the
  last closed tab, Ctrl+Tab / Ctrl+Shift+Tab and Ctrl+PageDown / Ctrl+PageUp, Alt+1..8 and Alt+9 (last). The tab
  strip is always on top, with a "+" after the last tab and a close button on hover; drag a tab sideways to reorder
  it, or drag it off the bar in any direction (about 56 dp), like Chrome or Windows 11 File Explorer: let go on
  the tab strip of any Files window (this one too) it goes where a line marks the spot, and a window left with
  no tabs closes; let go anywhere else (a folder view, the desktop) it opens in a window of its own at the
  pointer, with its back and forward history (the last tab of a window stays). The drag is a system drag
  (`DRAG_FLAG_GLOBAL_SAME_APPLICATION`, mime type `application/x-pcfiles-tab`, the tab as text from
  `TabSession.encodeTab`): only Files windows see it, and only their tab strips take it; middle click closes it, right click has New  tab, Reopen, Move tab to new window (the last tab of a window stays), Close other tabs, Close tab. Folders open in a new tab with Ctrl+Enter, the context menu or a middle click.
  Each tab has its own back and forward history.
- **Look**: the family look of the other PC apps (tonal icon tiles, pill rows, rounded dialogs and menus, Material You colors in light and dark); `ui/Design.kt` holds the shared pieces.
- **Sidebar**: Recent, Home, Documents, Downloads, Pictures, Music, Videos, Trash; then every mounted volume
  Android exposes (SD cards, USB drives, other partitions vold mounts), with a usage bar and an Eject button for
  removable ones, and the phones and cameras plugged in over USB (MTP and PTP), each with its name, which open in
  DocumentsUI; then the user's bookmarks (Ctrl+D or the menus; rename, remove). Right click opens, opens in a
  new tab or window, shows properties, empties the trash. The sidebar is resizable (drag its edge) and F9 hides it.
- **Bookmarks in file dialogs** (main menu, off by default): the bookmarks also show as places in the system's
  file picker, so another app's Open or Save dialog reaches them (#486). `BookmarksDocumentsProvider`
  (`org.lineageos.pcfiles.bookmarks`, readable only by the system's picker) extends the platform's
  `FileSystemProvider`: one root per bookmarked folder that exists, the absolute path as the document id, and only
  paths inside a listed bookmark are served. Changing the bookmarks or the switch tells the pickers the roots changed.
- **Path bar**: one button per folder from Home or the volume (or "Device" for paths outside storage). After going
  up, the deeper folders stay on the bar, dimmed, so you can go back down. Click the empty part or press Ctrl+L to
  type a location (`~`, `~/Music`, absolute, relative, `file://`); a file's path opens its folder with it selected.
  Crumbs take drops and have a context menu.
- **Views**: list (Name, Size, Type, Modified; in Recent and search results Location; in the trash Original location
  and Trashed on) with sortable columns (click again to flip) and resizable columns (drag their left edge); grid
  with previews of images, videos, album art, the first page of PDFs and icons of APKs. Ctrl+1 / Ctrl+2 or the
  header button switch views; Ctrl++ / Ctrl+- / Ctrl+0 or Ctrl+wheel zoom (4 list sizes, 5 grid sizes). Folders
  come first; names sort naturally ("file2" before "file10", accents and case ignored). Sorting is also in the
  view menu (for the grid). Folders show their item count as size. Scrollbars on the right (`PcUiCompose` from
  vendor/pc/ui): they show while the view scrolls or the pointer moves over it, the thumb drags and a click in the
  track moves a page. A mouse drag in the side bar, the path bar and the dialogs scrolls them; in the list and the
  grid it keeps drawing the selection rectangle.
- **Search**: typing a letter in a folder starts a search with it (Ctrl+F toggles the search bar). It searches the
  folder, or every folder below with "Subfolders"; matching ignores case and accents and every word must match.
  Results stream in and show their folder. In Recent and Trash it filters the list.
- **Selection**: click, Ctrl+click (toggle), Shift+click (range), Ctrl+Shift+click (add a range), a selection
  rectangle dragged from empty space (Ctrl adds), Ctrl+A, arrows / Home / End / PageUp / PageDown (Shift extends),
  Escape clears. A pill at the bottom right shows the selection and its size.
- **Touch** (touchscreen and stylus, DocumentsUI's model): a tap opens. A long press on an item selects it and
  starts selection mode: items show checkboxes and a tap toggles them (unselecting the last one ends it); keep
  the finger down after the long press and drag it over other items to select the ones in between (at the top
  or bottom edge the view scrolls). A long press on a selected item followed by a drag starts the drag and drop
  of the selection, to other apps too; lifting the finger instead opens the selection's menu. A long press on
  empty space opens its menu. A finger that moves before the long press scrolls. A touchpad is a mouse here
  (its events come from `SOURCE_MOUSE`, though Android reports its fingers as `TOOL_TYPE_FINGER`).
- **Clipboard and transfers**: Ctrl+C, Ctrl+X (cut items are dimmed), Ctrl+V, "Paste into folder", between tabs
  and windows, and with the desktop: Copy and Cut also go to Android's clipboard (the files' `content://` URIs,
  copy or cut in the clip's extras, `SystemClipboard`), and a window that gets the focus takes the files the
  desktop (or another app) put there; text copied elsewhere replaces them, as on a desktop. Copies and moves run in the app (not the window) with progress (a ring in the header; the popup
  lists each operation with bytes or items and a cancel button), and a foreground service with a notification when
  they last more than a second. Conflicts ask Replace (Merge for two folders) / Skip / Keep both / Cancel, with
  "Apply to all". A move within a volume is a rename; otherwise files are copied to a hidden `.name.part` file
  that replaces the target only when complete, then the source is removed. Pasting into the same folder makes
  "name (copy).ext".
- **Trash** (the same word everywhere: "Trash" for the place and "Move to trash" for the action, "Lixeira" and "Mover para a lixeira" in Portuguese; the desktop's menus use it too): Delete moves to the trash of the item's volume (freedesktop.org layout: `.Trash/files` and
  `.Trash/info/*.trashinfo` at the volume root, so trashing is a rename). The Trash place lists every volume's
  trash with where each item came from and when; Restore (the folders on the way are made again, a taken name gets
  a number), Delete permanently, Empty trash. Items that cannot go to the trash (a read-only volume) can be
  deleted permanently instead.
- **Copy as path**: "Copy as path" in the menu of files and folders (and of a path bar folder), Ctrl+Shift+C, puts
  the paths on the clipboard as text, one per line, as the Linux containers (PcTerminal) see them, so they paste
  into a shell or a file dialog there: the user's storage is the container's home, so
  `/storage/emulated/10/Download/a.txt` is copied as `~/Download/a.txt`; a volume vold mounts (SD card, USB drive)
  as `/media/<uuid>/...`; a path the containers do not see (a partition Disks mounts) as Android names it. Paths
  are copied as they are, without quotes. It replaces the files Copy and Cut put on the clipboard (`core/LinuxPaths`).
- **More operations**: Shift+Delete deletes permanently after a confirmation; F2 renames (the name without its
  extension is selected first); Ctrl+Shift+N new folder; Compress to zip; Extract here (one top folder comes out
  as it is, several items go into a folder named after the archive; entries pointing outside are refused);
  Properties (Ctrl+I or Alt+Enter: type, size counted live with items, location, modified, accessed, free space);
  Ctrl+Z undoes rename, move, copy, new folder, compress, extract and trash.
- **Failed copies and moves**: when items cannot go into a folder, the message says why when the system tells it:
  no permission to write there (a Linux system's root-owned folders on a disk from Disks: only folders the disk's
  owner owns are the person's, see PcDisks), a read-only disk, or no free space; other failures count the items.
  Every failure is logged with the system's own message (`PcFiles: COPY failed: <path>: <reason> <message>`), so a
  log from Diagnostics tells the cause (`core/WriteFailures`).
- **Drag and drop**: dragging items (by touch: a long press on selected items, then a drag) starts a system drag of `content://` URIs, so they go to other tabs (resting
  on a tab switches to it), folders, places, crumbs, other windows of the app and other apps. Within a volume
  items move, to another volume they are copied. Items dropped from other apps are copied in, unless their URI
  names a file of the user's volumes (the desktop's and the media store's URIs tell their path): those move or
  copy like the app's own.
- **Opening**: double click, Enter or a tap on a touchscreen opens with the default app ("Open with <app>" in the menu); "Open with other
  app" lists every app for the type, and each Linux app of the containers that opens it ("GIMP (Linux, debian)",
  from PcWayland's `LinuxAppsProvider`; `ACCESS_SHORTCUTS` reads it), which PcWayland's `OpenWithActivity` opens
  with the file (a file of the storage is the same path in the container's home; others are copied in first).
  Folders open in place. Share sends files to the share sheet. Set as wallpaper (an image Android decodes: not SVG
  or TIFF) opens the system's wallpaper preview (`WallpaperManager.getCropAndSetWallpaperIntent`, Wallpaper & style),
  where the image is set on the home screen, the lock screen or both; without that preview, the apps that take
  `ACTION_ATTACH_DATA`. APKs go to the
  package installer. Files the app opens are listed in Recent with the files that changed lately (media store).
- **Context menus**: built as groups, in the order GNOME Files uses as a reference (its layout only, not its look):
  open (Open, Open with other app, new tab, new window), clipboard (Cut, Copy, Paste into folder), edit (Rename,
  Compress, Extract here), share and organize (Share, Set as wallpaper, Copy as path, bookmark, keep offline, lock
  vault), delete (Move to trash, Delete permanently), Properties. An item that does not apply is left out, and one
  divider separates two groups that still have items (`core/MenuLayout`), so hiding items never leaves dividers next
  to each other or at the edges. Rows are desktop sized (36 dp), every row has its icon in one column (an item
  without one, or an unchecked option, keeps the space empty so labels line up), shortcuts are on the right. The
  header's view and main menus use the same rows.
- **Hidden files**: Ctrl+H (shared by every window). Back / forward / up: Alt+Left / Alt+Right / Alt+Up,
  Backspace goes back, Alt+Home goes Home. F5, Ctrl+R or the header's Reload button (next to Up) reloads (folders
  also reload by themselves through inotify). The main menu lists the keyboard shortcuts.
- **TalkBack**: each file or folder is one item that reads its name and columns and says when it is selected.
  Activating it (double tap, or Enter on the TalkBack focus) opens it like Enter, and the actions menu has Select or
  Unselect (#583). Clicks are handled once for the whole list, so these actions are set on each item by
  `itemSemantics` in `ItemViews.kt`.
- Texts in English (`res/values`) and Brazilian Portuguese (`res/values-pt`).

## Vaults

A vault is a folder whose files are encrypted and open only with its password. Nothing changes until the person
makes one: right click in a folder, "New vault", a name and a password (at least 8 characters, typed twice).
Opening the vault folder asks for the password; the files then show, decrypted, in the folder `~/mnt/<vault name>`
(the vault opens there, in this window or in a new tab), where every app sees and edits them as normal files. On
disk the vault folder only holds encrypted files with encrypted names, a `.pcvault` header and a `.nomedia` file;
it can be copied or backed up as it is.

It locks (the `~/mnt` folder goes away) when the person chooses "Lock vault" (in the menu of the vault folder, of
its open folder's background, or of its bookmark), when the screen turns off, after 10 minutes without any app
touching it, and when this app's process ends. "Lock vault" waits for apps to close the vault's files; the screen
off and the idle timer do not wait, and a file still open then gives an error. The password cannot be recovered: a
vault whose password is lost stays locked.

How (`core/Vault.kt`, `src/vault/VaultManager.kt`):

- Keys: a random 256 bit master key, stored in `.pcvault` encrypted (AES-256-GCM) with a key derived from the password
  by scrypt (N=2^16, r=8, p=1, 64 MiB; Conscrypt's `SecretKeyFactory` "SCRYPT") or, on a system without it,
  PBKDF2-HMAC-SHA256 with 600000 iterations; the header names the one used. A wrong password fails the GCM tag. Three
  keys come from the master key by HMAC-SHA256: content, names, name nonces.
- Names: AES-256-GCM with a synthetic nonce (HMAC of the name), base64url. The same name gives the same stored name,
  so a file is found without listing its folder, and renaming a folder is one rename; the price is that two files of
  the same name in different folders have the same stored name. Names are limited to 160 bytes.
- Contents: 64 KiB chunks, each AES-256-GCM with its own random nonce and authenticated with the file's random id,
  the chunk's number and whether it is the last one, so chunks cannot be swapped, moved to another file or cut off.
  Reading at any offset decrypts only the chunks it needs; sizes come from the file length.
- Serving: an open vault is a `ShareStore` (`VaultStore`) served by the same `FuseServer` as SFTP shares: pc-sharesd
  mounts a FUSE folder at `~/mnt/<name>` (`MOUNT proto=fuse`, no daemon change) and hands over its descriptor. The
  decrypted content is never written to the vault; a file being written lives in this app's private `no_backup`
  folder until it is closed, then it is encrypted next to the old one and replaces it. Leftovers there are deleted
  when the app starts. `ShareManager` keeps the vault mounts (`otherServed`) and its foreground service keeps the
  process, and so the mount, alive while a vault is open.
- Why not fscrypt: the user's storage already has the user's fscrypt policy, and fscrypt does not allow a different
  policy on a folder inside an encrypted one; the app also reaches that storage through MediaProvider's FUSE, where
  the fscrypt ioctls do not pass. App level encryption also makes the vault a plain folder that can be copied to a
  USB drive or a share and opened on another PC.

## Network shares

The sidebar's **Network** section lists the saved connections and "Connect to server". A connection is a **mounted
folder**: `~/mnt/<name>`, that is `/storage/emulated/<user>/mnt/<name>` for apps (backed by
`/data/media/<user>/mnt/<name>`). Every app, the file pickers (DocumentsUI lists it like any folder, so the shares
reach other apps' pickers without a DocumentsProvider of our own) and the Terminal see it as a normal folder, so
browsing, opening (the kernel streams the file as the app reads it), copy and move with progress and cancel,
rename, delete and new folders are the ordinary operations. The folder exists only while the share is connected;
dropping files into or out of a share copies (a share counts as a volume of its own); Move to Trash does not apply
there (the trash is on the local volume), so Delete asks to delete for good. A `.nomedia` file in `~/mnt` keeps the
media scanner out of the shares.

| Kind | Server side | How it is mounted |
|---|---|---|
| Windows (SMB) | Windows, Samba, NAS: SMB 2 and 3, user and password, guest, optional domain, port | kernel `cifs`, mounted by `pc-sharesd`; the share is `share` or `share/folder` (`\\server\share` and `smb://server/share` also work); `DOMAIN\user` in the user field gives the domain |
| NFS | NFS 4.2, falling back to 3 | kernel `nfs`, mounted by `pc-sharesd`; a button lists the server's exports (RPC to its mount daemon, like showmount) |
| SFTP | any SSH server; server keys Ed25519, ECDSA and RSA (SHA-2) | [JSch](https://github.com/mwiede/jsch) in this app, mounted as FUSE; JSch loads its algorithms by class name, so `proguard.flags` keeps it from R8, and its Ed25519 check goes through `SshEd25519Signature` (Conscrypt reads only encoded Ed25519 keys) |
| FTP, FTP with TLS | explicit TLS, or implicit on port 990 | [Apache Commons Net](https://commons.apache.org/proper/commons-net/) in this app, mounted as FUSE |
| WebDAV, WebDAV (HTTPS) | Basic login or none; WebDAV (HTTPS) uses TLS on any port (8443, 9443...) | own HTTP/1.1 client (`shares/HttpLink`), mounted as FUSE |

- **Adding**: the form takes the kind, name, server, port (empty is the default), folder, guest or user and
  password, the domain (SMB) and "Connect when I sign in". "Find servers" lists what is on the network: the
  names machines announce with mDNS (`_smb`, `_sftp-ssh`, `_ftp`, `_nfs`, `_webdav`, `_webdavs`), plus a scan of the
  local subnet (up to a /24) for the ports of SMB, NFS, SFTP and FTP; Windows machines found that way give their name
  by NetBIOS (UDP 137). WS-Discovery is not used.
- **Passwords** are encrypted with an AES-256 GCM key in the Android Keystore (`ShareVault`; the connection's id is
  the associated data) and only the encrypted text is saved in the preferences. They are handed to `pc-sharesd`
  over its socket for a mount and never written anywhere else. SFTP remembers the server's key the first time and
  refuses a different one before sending the password; editing and saving the connection trusts the new key.
- **Certificates** (WebDAV (HTTPS), Nextcloud, port 443): a certificate the system trusts for the address works as
  always. One it does not trust (self-signed, or not naming the host or IP address) stops the connection and Files
  asks: the dialog shows the server and port, the SHA-256 fingerprint, whom the certificate was issued to and its
  validity dates. Only "Trust" remembers that certificate, by fingerprint, for that server and port
  (`ShareRepository`, preference `certificates.<id>`, lines `host port fingerprint`), and from then on only it is
  accepted there besides what the system trusts. A different certificate later stops the connection again with a
  warning that it changed and asks again; nothing is accepted without the person. The connection form lists the
  trusted certificates with "Keep the trusted certificate" (unchecked, saving forgets them); changing the server
  forgets the old server's ones, and removing the connection forgets all. `PinnedTrustManager` (`core/Certificates.kt`)
  wraps the platform trust manager (system and user CAs, network security config): the system check first, the pin
  only when the system refuses, and the same for the host name check after the handshake; there is no trust-all.
  `HttpLink` keeps one TLS setup per port so sessions resume. Without a saved connection (the browser sign in of
  Nextcloud, Drive, OneDrive, Dropbox) only the system decides.
- **Mounting** (`pc-sharesd`, `daemon/`): a root service like Disks' `pc-disksd`; init starts it when the boot
  completes and the app starts it with `ctl.start`. It serves only Files' own uid of any user (read from
  `packages.list`, as `pc-disksd` does) and mounts at `/data/media/<uid/100000>/mnt/<name>` with `nosuid,nodev,noexec`
  and the label `media_rw_data_file`, owned by `media_rw` (the storage service reads it; `noperm` for cifs,
  access control is the server's). It gets numeric addresses only (the app resolves names), refuses names with
  `/` and options that would add mount options (a comma in the password is doubled as cifs wants), and unmounts
  every share of a user that stopped (its emulated storage, `/mnt/user/<id>/emulated`, is no longer mounted), a
  few seconds after logout. Init unmounts the rest at shutdown. Unmount fails with "in use" while an app has a file
  open; the app reports it.
- **SFTP, FTP, WebDAV** have no kernel client, so Files serves them: `pc-sharesd` opens `/dev/fuse`, mounts it on
  the folder and passes the descriptor to the app, and `FuseServer` (`core/`, plain Kotlin) answers the kernel with
  calls on a `ShareStore` (`SftpStore`, `FtpStore`, `WebDavStore`). Files are read in 1 MiB pieces; a file opened for
  writing is kept in a temporary file in the app's cache and sent when it is closed. A foreground service
  (`ShareService`, type `specialUse`) keeps the process alive while any is mounted; if the app dies the mount is dead
  until Files starts again and unmounts it.
- **Reconnecting**: connections marked "Connect when I sign in" are mounted by `ShareBootReceiver`
  (`BOOT_COMPLETED` of the user, after the storage is unlocked). This is why `ShareService` is `specialUse`:
  Android 15+ refuses a `dataSync` foreground service started from `BOOT_COMPLETED`, and `dataSync` is limited to
  6 hours a day, too short for a mount (#559).
- **Kernel**: SMB and NFS need `CONFIG_CIFS=y` and `CONFIG_NFS_FS=y` (`device/pc/pc_x86_64/kernel/config.d/netshares.config`).

## Sharing folders

The other way round: this PC serves folders to phones, TVs and other computers on the network, over SMB 2 and 3 (what
Windows, macOS, Android file managers and media players open). **Off by default.**

- **Where**: right-click a folder, **Share on the network** (or **Sharing options** for one already shared), and the
  sidebar's **Share folders on the network** (Network section), the Sharing page: the switch, what the server is
  doing, the computer's name (15 letters, digits or hyphens; it starts as the device name), the user name and
  password, and the shared folders with their access, to change or stop.
- **Per folder**: the name on the network (`\\NAME\<name>`), and who opens it: the people with the user name and
  password (read only, or read and write), or anyone on the network (always read only). There is one user name and
  password for all the password folders; the first folder with a password asks for them. Folders are the user's
  own storage (any folder in it, or all of it), except other apps' private folders (`Android/data`,
  `Android/obb`) and `~/mnt` (the network shares mounted there). Sharing a folder while the switch is off turns it
  on.
- **Only on private networks**: wired networks and Wi-Fi with a password. On open Wi-Fi (no password, or Enhanced
  Open) the server pauses and the page says so; mobile data is never used. The server listens only on the
  interfaces of the private networks it is on (`bind interfaces only`), and follows the networks as they change.
- **Found by others**: mDNS (`_smb._tcp`, `NsdManager`) for Android, macOS and Linux file managers; WS-Discovery
  (UDP 3702, with its metadata over HTTP on 5357) puts the PC under Windows' Network as a computer, and an LLMNR
  responder (UDP 5355) answers for its name, so `\\NAME` opens it on Windows. `\\<address>` always works; the
  page shows both.
- **How**: the kernel's SMB server (`ksmbd`, built in: `device/pc/pc_x86_64/kernel/config.d/smbserver.config`) with
  its user space, [ksmbd-tools](https://github.com/cifsd-team/ksmbd-tools) (`external/ksmbd-tools`, built with GLib by
  aospext into `/vendor/bin/ksmbd.tools`). `pc-sharesd` keeps each user's shares and the account (only the NT hash,
  MD4 of the password, as SMB needs; the password itself is not kept anywhere) in `/data/misc/pc_smb/users`, writes
  `ksmbd.conf` and `ksmbdpwd.db` in `/data/misc/pc_smb/ksmbd` when the server starts, and starts `ksmbd.mountd` and
  stops it with `ksmbd.control -s` (the binary acts by the name it is started as). Each share is the folder on the
  lower file system (`/data/media/<user>/...`, resolved and checked to stay in the user's storage); everyone reads and
  writes it as `media_rw` (files 0660, folders 0770, group `media_rw`), like the storage service, so apps see the
  new files at once. No DOS attributes in xattrs, no crossing into other mounts, no symlinks followed. A change to the
  shares or the account restarts a running server, so a folder no longer shared stops working at once.
- **Lifetime**: `SharingService` (foreground, `specialUse`, notification "Sharing folders") runs while the switch is
  on, watches the networks and starts or pauses the server; at login (`ShareBootReceiver`) it starts again when the
  switch was left on. `pc-sharesd` stops the server when the user who shares logs out (their storage is locked
  again).

### Protocol of the file server (pc-sharesd)

One request per connection, like the mounts; values percent-coded UTF-8; the answer ends with `OK ...` or
`ERR code=<code>` (`bad_request`, `bad_path`, `name_taken`, `too_many`, `no_shares`, `no_account`, `unsupported`,
`denied`, `start_failed`, `failed`).

| Request | Does |
|---|---|
| `SERVER_STATUS` | `EXPORT name= path= ro= guest=` per share of the caller, `ACCOUNT user=` when set, then `OK running= mine= supported=` |
| `SERVER_ACCOUNT user= pass=` | sets the account (letters, digits, `._-`, up to 47; password up to 128 bytes) |
| `SERVER_EXPORT name= path= ro= guest= [old=]` | adds a share, or replaces the one named `old` (or `name`); `path` is relative to the user's storage, empty is all of it; guest implies read only; up to 32 |
| `SERVER_UNEXPORT name=` | removes a share |
| `SERVER_START host= iface=` | runs the caller's shares under the NetBIOS name `host` on the interfaces `iface` (`eth0,wlan0`); nothing happens when the running server already has exactly that |
| `SERVER_STOP` | stops the server (only its owner's Files, or root) |

## Cloud storage

Cloud accounts are connections like the network shares (same form, same Network section of the sidebar, same
`~/mnt/<name>` folder served through FUSE by a `ShareStore`), so browsing, open, copy, rename, delete and new folder
work as for any share. Their icon is a cloud.

| Kind | How it signs in | Store |
|---|---|---|
| Nextcloud or ownCloud (also "secure") | **Login flow v2**: "Sign in with the browser" opens the server's page, the person signs in there and the app collects an app password by polling; no password is typed into Files | `NextcloudStore`: WebDAV at `<site folder>/remote.php/dav/files/<user id>` through `WebDavStore`; the user id comes from the server's `current-user-principal` (it may differ from the login, for example an e-mail address) |
| Google Drive | OAuth 2 with PKCE in the browser (redirect `http://127.0.0.1:53682/`) with the person's own Desktop app client (client ID and secret, like rclone) | `DriveStore`: Drive v3 REST, ranges for reads, resumable uploads, Delete goes to Drive's trash |
| OneDrive | OAuth 2 with PKCE in the browser (redirect `http://localhost:53682/`); the refresh token is saved like a password | `OneDriveStore`: Microsoft Graph, by path, upload sessions, recycle bin |
| Dropbox | same, with `token_access_type=offline` | `DropboxStore`: API v2, upload sessions, deleted files |
| Any WebDAV server | the existing WebDAV kinds | `WebDavStore` |

- **Nextcloud form**: Server is the host or IP address, "Folder of the site on the server" is the folder the site
  lives in (`nextcloud` for `https://host/nextcloud`) and goes before `remote.php`; "Folder" is a folder inside the
  account. A user and password (or app password) may also be typed instead of the browser sign in.
- **HTTP** (`HttpLink`, `WebDav.kt` in core): port 443 uses TLS even with the plain kind. A server typed as a URL
  (`https://host:8443/dav`, `http://...`, `davs://...`) fills the kind, port and folder (`ServerAddresses`; Nextcloud's
  folder is the site folder). Plain HTTP answered by a TLS port (nginx's 400 "plain HTTP request was sent to HTTPS
  port", Apache's and Go servers' versions, or a TLS record) says the server wants HTTPS (`HttpsRefusals`). Redirects on the same host
  are followed (http to https sticks for later requests, never https to http); trailing newlines of a pasted password
  are dropped. Errors: 401/403 is a wrong login, 404 at `remote.php/dav` is "no Nextcloud at this address", 404 below
  it is a missing folder, and a TLS certificate that is not trusted or does not name the address (self-signed, IP
  address) asks whether to trust it (Network shares, "Certificates") instead of reading as a wrong password.
- **Credentials** go to `ShareVault` (AES-256 GCM key in the Android Keystore), like every share password. For the
  OAuth services the vault entry holds the refresh token and the client secret; the client ID is the connection's
  `domain`. Access tokens stay in memory.
- **Subfolder installs** (https://example.org/cloud): the "Folder of the site" field holds `/cloud`.
- **Google Drive, OneDrive and Dropbox use the person's own app.** Files ships no client IDs, so the three are always
  in the form. Choosing one opens **How to connect** (numbered steps, a button to the provider's console and a button
  to copy the redirect address); the form then asks for the client ID (Drive also the client secret, which Google
  documents as not secret for a Desktop client) and signs in in the browser with PKCE. The same steps exist for
  Nextcloud, WebDAV, SMB, NFS, SFTP and FTP (`ui/HowTo.kt`, strings `howto_*`).
  - Drive: Google Cloud project, Google Drive API on, OAuth consent screen External with the person as test user and
    publishing status In production (otherwise Google ends the sign in every 7 days; the "unverified app" warning is
    expected), then an OAuth client ID of type Desktop app. Scope: full `drive`.
  - OneDrive: Entra app registration for any organizational directory and personal accounts, platform "Mobile and
    desktop applications" with redirect `http://localhost`, public client flows allowed, delegated permissions
    `Files.ReadWrite`, `offline_access`, `User.Read`; the Application (client) ID goes in Files.
  - Dropbox: Scoped access app with Full Dropbox, redirect `http://localhost:53682/`, permissions
    `files.metadata.read/write`, `files.content.read/write`, `account_info.read`; the App key goes in Files.
- **Pinned folders**: Add to bookmarks (Ctrl+D) works for any folder, local or inside a share. Clicking one inside a
  share that is not connected connects it first.
- **Offline folders**: "Keep offline" on a folder (or on a connected account) copies it to `Cloud/<connection>/<folder>`
  and lists it in the sidebar's **Offline** section with its state (waiting, syncing, synced, failed) and the
  conflicts kept. A WorkManager job (`OfflineWorker`) runs every 6 hours on an unmetered network, and also on the
  charger when "Sync only while charging" is on in the entry's menu; "Sync now" runs at once on any network. The sync
  (`OfflineSyncer`, `core/`) reads the server by itself, so the share need not be mounted. A file changed on one side
  goes to the other; changed on both, the local file is renamed `name (conflict <date>).ext`, the server's file comes
  down under the name, and both are on both sides. A file deleted on the server is deleted here unless it changed here;
  a file deleted here comes back. "Stop keeping offline" leaves the local copy as an ordinary folder. Only connections
  served by the app (not SMB or NFS) can be kept offline.
- **File pickers**: `CloudDocumentsProvider` (`org.lineageos.pcfiles.cloud`, readable only by the system's picker)
  lists each cloud account as a root of DocumentsUI and other apps' pickers: browse, open (downloaded to the cache),
  save (uploaded when the app closes the file), create, rename and delete.
- **Permissions**: WorkManager adds its own. `Android.bp` gains `androidx.work_work-runtime`.
- **Later**: Nextcloud single sign on through the Nextcloud app (its AIDL service, GPL-3.0-or-later library), Box,
  pCloud, Google Docs export, an offline file-level state badge.

## Other apps' files

Apps that offer their files to the system's file picker (a `DocumentsProvider`: Google Drive, the Nextcloud,
Dropbox and OneDrive apps, Termux and others) are listed in the sidebar's **Apps** section, one entry per root,
with the provider's icon and its summary (the account) under the name. Clicking one opens it like a network share:
`AppProviders` asks the provider for its root folder, pc-sharesd mounts a FUSE folder at `~/mnt/<name>` and a
`FuseServer` answers with a `ProviderStore`. Browse, open, copy in and out, drag and drop, new folder, rename, move
and delete then work as in any folder, and the Terminal and other apps see the folder too while it is open. The
person's own Google Drive, OneDrive and Dropbox connections ("Cloud storage") are separate and unchanged.

- **Which providers**: `PackageManager.queryIntentContentProviders` with `DocumentsContract.PROVIDER_INTERFACE`
  for the running user, with DocumentsUI's rules (exported, `grantUriPermissions`, read and write permission
  `MANAGE_DOCUMENTS`, the app not stopped). Left out (`ProviderRoots.isNative`): what Files shows itself
  (external storage, media, downloads, MTP, its own providers), the developer tools' bug reports and traces,
  DocumentsUI's archives, roots without a top folder and roots marked advanced. An app installed but never opened
  shows up after it is opened once. The list follows installs, removals and the providers' notices on their roots.
- **Names**: the root's title; "title (summary)" when two roots share a title (two Google accounts); a number when
  a share or vault already has the name (`ProviderRoots.mountNames`).
- **What a document allows**: its `FLAG_SUPPORTS_*` flags. Writing, deleting, renaming or moving what the provider
  does not allow fails like a read-only folder. Writes replace the content (`"wt"`, else `"w"` and a cut to size)
  or create the document first.
- **Virtual documents** (Google Docs, Sheets, Slides): shown read-only as their export, `.docx`, `.xlsx`, `.pptx`,
  or another type the provider offers (`ExportTypes`); one with no export (Forms) is not listed. Their size reads 0
  until the first open (the folder serves them with direct I/O, so programs read them to the end).
- **Slow or dead providers**: the binder client is unstable (a provider that dies does not end Files, which also
  serves the shares and vaults), and every call has a time limit (roots 5 s, folders 15 s, opening a file 60 s).
  A provider that does not answer gives an error to the folder that asked; the window stays responsive.
- **Changes**: a listed folder follows the provider's notices; a listing the provider is still loading
  (`EXTRA_LOADING`) shows what came and reloads when the rest arrives.
- **Hide and disconnect**: the entry's menu has "Disconnect" while it is open (or the button next to it) and
  "Hide from sidebar". "Show hidden apps" at the end of the section lists the hidden roots; a click shows one again.
- **Code**: `core/AppDocuments.kt` (roots, names, hidden roots, document names, export types, `DocumentTree`, the
  path to document id cache); `src/apps/`: `AppProviders`, `ProviderStore`, `ProviderLink`; `ui/AppDialogs.kt`.
- **Limits**: a provider that hands a pipe (many cloud apps) is downloaded whole before the first byte is read, into
  the app's cache, and that copy is deleted after 30 s without reads. Thumbnails come from the file itself, not
  from the provider's thumbnails. Paging of very large folders is left to the provider. Search does not use the
  provider's search.

## Audio CDs

A music CD in an internal or USB optical drive shows up in the sidebar's **Apps** section as **Audio CD** (or the
album's name, when the disc carries CD-Text), with the number of tracks and the length under it (#707). Data CDs and
DVDs are different: vold mounts them read only and they show as a volume.

- **Play**: click the disc; its folder (`~/mnt/Audio CD`) holds `Track 01.wav`, `Track 02.wav`... (`01 <title>.wav`
  with CD-Text). Open one in any music app, or pick the tracks from a music app's file picker: the disc is a root of
  the system's picker too. Seeking works; the drive is read while the track plays.
- **Rip to Music** (the disc's menu): every track as FLAC into `Music/<album>` of the person's storage, or
  `Music/Audio CD <date>` without CD-Text, with the title, album, artist and track number as tags. It runs as an
  operation with progress and can be cancelled; a track that cannot be read is reported and left out, never saved with
  a gap. Copying a track out of the disc's folder saves it as WAV instead.
- **Eject** (the disc's menu): lets go of the folder and opens the tray.
- **How**: `AudioCdProvider` (`src/audiocd/`) is a documents provider whose roots are the discs pc-sharesd finds
  (`CD_LIST`, cached for 10 s). A track is served with `StorageManager.openProxyFileDescriptor`: a 44-byte WAV header,
  then the PCM that `CD_READ` returns, read two seconds ahead (`core/AudioCd.kt`, `WavTrack`). Files lists this
  provider like another app's (`ProviderRoots.isNative` lets it through), so the sidebar entry, the `~/mnt` folder and
  its unmounting come from "Other apps' files". The rip reads each track whole with a strict `CD_READ` and encodes it
  with `MediaCodec` (`audio/flac`, Codec2's `c2.android.flac.encoder`); `FlacHeader` turns the encoder's codec config
  into the file's header, with the track's length in STREAMINFO and the tags in a VORBIS_COMMENT.
- **Disc in, disc out**: vold scans a drive again when the kernel reports a media change, and the provider follows
  vold's `onDiskScanned` (`StorageEventListener`) to tell the roots' readers. The kernel only polls drives when
  `block.events_dfl_poll_msecs` is set, which the device does at boot (2 s, as systemd does on Linux). A drive still
  reading a disc it was just given (`state=busy`) is asked again every 3 s, up to 10 times.
- **pc-sharesd** (`daemon/src/cdaudio.c`, root): the table of contents with `CDROMREADTOCHDR`/`CDROMREADTOCENTRY`, the
  CD-Text with `SG_IO` (READ TOC format 5, titles and performers of the first language, ISO 8859-1), the audio with
  `CDROMREADAUDIO` (24 sectors at a time, three tries, then sector by sector) and `CDROMEJECT`. The last audio track
  of a CD-Extra (audio then a data session) ends 11400 sectors before the data track. Each disc gets its FreeDB id,
  so a new disc in the same drive is a new root.

### Protocol of the audio CDs (pc-sharesd)

One request per connection; values percent-coded UTF-8.

| Request | Does |
|---|---|
| `CD_LIST` | `DRIVE name= state=` per drive (`disc`, `empty`, `open`, `busy`, `unknown`); per disc `DISC drive= leadout=`, `TRACK drive= number= start= sectors= audio=` per track (data tracks too) and `TEXT drive= track= title= performer=` (track 0 is the disc); then `OK` |
| `CD_READ drive= lba= count= [lenient=1]` | `OK bytes=<count x 2352>`, then the raw CD-DA (16-bit little-endian stereo, 44.1 kHz). A strict read closes the connection at a sector that does not read; a lenient one (playback) sends silence for it |
| `CD_EJECT drive=` | opens the tray; `ERR code=busy` when the drive is in use |

## Storage access

The app reads and writes the user's volumes with `java.io` under its all files access
(`MANAGE_EXTERNAL_STORAGE`, granted to platform-signed apps; if its app op is not allowed yet, the app allows it
itself with `AppOpsManager.setMode`, which `MANAGE_APP_OPS_MODES` permits, and as a last resort shows a button to
the Settings page). Paths come from `StorageManager.getStorageVolumes()` of the running user, so with HSUM the
home is `/storage/emulated/10`; nothing assumes user 0.

Partitions that Disks (`packages/apps/PcDisks`) mounts are volumes too. Its service mounts them under
`/mnt/pcdisks/<label>`, and the mounts reach this app's mount namespace by propagation, so `StorageAccess` reads
them from the app's own `/proc/self/mountinfo` (`core/DiskMounts`); a background thread waits on that file
(`POLLPRI`, which the kernel raises on every mount change) and refreshes the sidebar. A folder named after its
partition (`sda1`, `nvme0n1p3`) is shown as "<size> volume". Their eject button sends the ordered broadcast
`org.lineageos.pcdisks.action.UNMOUNT` (extra `path`) to Disks, whose result code says whether it worked.

Phones and cameras on USB (MTP and PTP) have no mounted volume. `MtpDevices` reads the roots of the system's MTP
documents provider (`DocumentsContract.buildRootsUri("com.android.mtp.documents")`, the list DocumentsUI shows)
on a background thread and watches that URI with a `ContentObserver`, as DocumentsUI's `ProvidersCache` does, so
a device appears under Devices when it is plugged in and goes away when it is unplugged. A click opens the
device's root in DocumentsUI (`ACTION_VIEW` of `vnd.android.document/root`), which browses and copies its files.

`FileShareProvider` (`org.lineageos.pcfiles.files`, not exported) serves the files other apps open, receive or get
dragged, only under the user's volumes, through URI grants.

## System integration

- `MainActivity` declares `MAIN`/`LAUNCHER`/`APP_FILES` (with `DEFAULT`, which the taskbar's
  `default_workspace_desktop.xml` resolves with `MATCH_DEFAULT_ONLY`), and handles `VIEW` of
  `vnd.android.document/root` and `/directory` (the external storage provider's roots and folders, as Settings'
  storage page sends them), `file://` folders (`inode/directory`, `resource/folder`) and `VIEW_DOWNLOADS`, at
  priority 10 (a privileged app's priority counts, so it wins over DocumentsUI). A `content://` URI whose provider
  tells the path (the desktop's folders, the media store's) opens that folder; folders of other document
  providers are passed on to DocumentsUI. `org.lineageos.pcfiles.extra.PATH` opens a folder and
  `org.lineageos.pcfiles.extra.SELECT` selects an item in it (the desktop's "Show in Files").
- `TrashActivity` is an alias of `MainActivity` named "Trash" with its own icon (`ic_trash`, a light gray symbolic trash can with no background, like the minimal folder icons), the entry the
  desktop's Trash icon starts (Launcher3 places it once, see its README): the window opens on the Trash place,
  and `org.lineageos.pcfiles.extra.EMPTY_TRASH` (boolean) also asks to empty it, with the usual confirmation.
  `org.lineageos.pcfiles.extra.PLACE` (`recent` or `trash`) opens a place that is not a folder.
  `org.lineageos.pcfiles.extra.TAB` (internal, `NewWindowActivity`) carries a tab moved to a new window with its
  history; a dragged tab's window also gets launch bounds at the drop point.
- `TrashService` (action `org.lineageos.pcfiles.action.TRASH`, protected by the signature|privileged
  permission `org.lineageos.pcfiles.permission.TRASH_ITEMS`) moves the URIs in the intent's ClipData to the Trash, like Move
  to Trash, without opening a window. It is what the desktop's Trash icon calls when files are dropped on it.
- The sidebar lists Desktop, the folder whose files the desktop (Launcher3 of LineageOS for PCs) shows.
- `etc/pcfiles-sysconfig.xml` (`system_ext/etc/sysconfig`) disables DocumentsUI's `.LauncherActivity` alias with
  `<component-override>`, so there is one "Files" in All Apps.
- `MANAGE_DOCUMENTS` (signature|role, granted by the platform signature, no privapp entry) reads the MTP
  provider's roots; `<queries>` names its authority so the provider is visible to the app.
- `etc/privapp-permissions-pcfiles.xml`: `MOUNT_UNMOUNT_FILESYSTEMS` (eject; Disks' unmount receiver also
  requires it).
- `etc/default-permissions-pcfiles.xml`: `POST_NOTIFICATIONS` (progress of long operations) and
  `ACCESS_LOCAL_NETWORK` (Android 17 drops the app's packets to LAN addresses without it: SFTP, FTP and WebDAV
  servers and the search for servers). Both can be revoked; a share on the local network then fails at once with a
  message that names the permission instead of timing out (#538).

## Code

- `core/` (plain Kotlin, no Android): `Paths`, `Locations` (history, location field, up), `Places` and
  `StorageRoots`, `Breadcrumbs`, `FolderTabs` and `TabSession`, `Sorting` (natural order, columns), `Selection`
  (with keyboard, rubber band, touch selection mode and drag select), `Shortcuts` (the key table, keys allowed while typing, type to search),
  `FileTypes`, `Zoom`, `Bookmarks`, `Transfers` (clipboard, rules, drop policy, conflict names), `NameRules`,
  `Formats` (sizes, dates, search matching), `Uris` (content URI paths, external storage document ids),
  `DiskMounts` (Disks' mounts in mountinfo), and the
  file system side: `TransferEngine`, `Trash` (`TrashCan`, `TrashCans`, `TrashInfo`), `FileSystem` (lister,
  deleter, stats, search, recent), `ZipArchives`, `Undo`.
- `core/` network shares: `Shares` (connections, protocols, rules, the pc-sharesd line protocol), `FuseServer`
  and `ShareStore` (the FUSE protocol over a remote file system), `ShareDiscovery` (NetBIOS names, NFS exports),
  `Certificates` (fingerprints, trusted certificates per server and port, `PinnedTrustManager`).
- `core/` vaults: `Vault` (header, key derivations, names, chunked contents, `VaultStore`, `VaultRules`);
  `MenuLayout` (menu groups to rows with dividers). `src/vault/`: `VaultManager`; `ui/VaultDialogs.kt`.
- Other apps' files: `core/AppDocuments.kt`; `src/apps/`: `AppProviders`, `ProviderStore`, `ProviderLink`;
  `ui/AppDialogs.kt`.
- Audio CDs: `core/AudioCd.kt` (tracks, the `CD_*` protocol, FreeDB ids, names, `WavHeader`, `WavTrack`,
  `FlacHeader`); `src/audiocd/`: `AudioCdProvider`, `CdLink`, `AudioCdDrives`, `AudioCdRipper`; `daemon/src/cdaudio.c`.
- `src/shares/`: `ShareManager`, `ShareRepository`, `ShareVault`, `DaemonLink`, the stores, `HttpLink`,
  `ServerFinder`, `ShareService`, `ShareBootReceiver`. `daemon/`: `pc-sharesd` (C), its `.rc` and SELinux files.
- Sharing folders: `core/FileServer` (shares, name and account rules, network kinds, the `SERVER_*` protocol);
  `src/server/`: `ServerManager`, `SharingService` (networks, mDNS), `Discovery` (WS-Discovery, its metadata, LLMNR);
  `ui/SharingDialogs.kt`.
- `src/`: `FilesApplication` and `FilesServices` (what every window shares), `FilesViewModel` (one window: tabs,
  listings, search, selection, the command table), `FileJobs`/`FileOperations`/`JobService` (operations),
  `StorageAccess`, `MtpDevices` (phones and cameras on USB), `FilesSettings`, `FileShareProvider`, `FileLauncher`,
  `Thumbnails`, `FolderSources` (inotify watcher, recent files), `MainActivity` (intents), and the Compose UI in
  `ui/`.

## Tests

```sh
core/run_tests.sh                        # JUnit tests of core/ with external/kotlinc and JUnit from prebuilts
python3 -m unittest discover -s tests    # UI strings: both languages, plurals, placeholders, no em dash, every id used exists
tools/typecheck.sh                       # compiles core + Compose UI against the prebuilts (needs a previous build's out/)
make -C daemon                           # host build of pc-sharesd with -Wall -Wextra -Werror (no mounts as a normal user)
```

`core/run_tests.sh` runs every `class ...Test` declared in `core/tests` (file system tests use temporary
folders). `tools/typecheck.sh` needs the framework, MediaProvider, Connectivity and Wi-Fi module and coroutines
jars of a previous build, and compiles `vendor/pc/ui/compose` along in `out/soong/.intermediates`; it builds no APK. In Soong the core tests are
`PcFilesCoreTests` (`atest`-able).

## Build integration

- local manifest: `<project path="packages/apps/PcFiles" name="android_packages_apps_PcFiles" remote="pc" revision="lineage-24.0" />`
- `device.mk`: `PRODUCT_PACKAGES += PcFiles` (pulls `privapp-permissions-pcfiles.xml`, `pcfiles-sysconfig.xml` and
  `default-permissions-pcfiles.xml` and `pc-sharesd` through `required`)
- network shares: `BoardConfig.mk` adds `packages/apps/PcFiles/daemon/sepolicy/private` to
  `SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS`; the local manifest has `external/jsch` and `external/apache-commons-net`
  (forks of mwiede/jsch and apache/commons-net with an `Android.bp`); the kernel needs `config.d/netshares.config`

## Limits

- Not built with Soong or run on a device yet: only the host tests and the host typecheck have run.
- Only zip archives are compressed and extracted (java.util.zip); other archives open with whatever app handles
  them.
- Phones and cameras on USB are browsed in DocumentsUI, not in this app's own tabs.
- Shares: SMB needs the share's name (shares are not listed from the server); NFS gets the person's uid only
  through the server's own mapping (use `all_squash` or open permissions); SFTP has password and
  keyboard-interactive login only (no key files); FTPS trusts only the system certificates (WebDAV and Nextcloud
  also a certificate the person trusted); the browser sign in of Nextcloud needs a certificate the system trusts
  (type the user and an app password instead); WebDAV has Basic login only; Kerberos is not supported.
  The SFTP, FTP and WebDAV mounts and the mounts' visibility through MediaProvider's FUSE are not tested on a device.
- The selection rectangle (mouse) selects among the items on screen; it does not scroll the view. The touch
  drag select does.
- Ctrl and Shift do not change what a drop does (the system drag carries no keys): within a volume items move,
  across volumes they are copied. Use the clipboard for the other one.
- Vaults: not run on a device yet, and no host test covers them (the owner asked for no tests in this project); the
  idle time (10 minutes) is fixed; names over 160 bytes cannot be stored; there is no "change password" yet (the
  header format allows it: only the master key's wrapping changes).
- Recent is files changed lately (media store) plus files opened from this app, not every app's recent files.
- Audio CDs: not built or run yet, and QEMU's emulated CD drive does not read audio, so they need a real drive. No
  online lookup of album and track names (MusicBrainz, FreeDB): a disc without CD-Text gets "Track 01" names. No
  jitter correction like cdparanoia: a scratched disc may click, and the rip gives up on a track whose sectors keep
  failing. FLAC only for ripping (copy the WAV files for uncompressed audio). The MD5 of the audio in STREAMINFO stays
  empty (allowed; `flac -t` cannot check it).
- SELinux: the device is permissive; the app runs as `platform_app` and its access under enforcing is not checked.
- Sharing folders: not built or run yet (it compiles for the first time in the full build). Windows 10 and 11 refuse
  guest (no password) access by default, so use a folder with a password there. No Kerberos, no NetBIOS name
  service (UDP 137), no Time Machine. One user name and password for all the password folders. Files written by
  other devices are not in the media store until it scans them. One user of the PC shares at a time.

## License

Apache License 2.0, see [LICENSE](LICENSE). Copyright 2026 Mateus Seiboth. Third-party code keeps its own
license (see Credits).

## Credits

This app is part of LineageOS for PCs and builds on:

- [LineageOS](https://lineageos.org) ([GitHub](https://github.com/LineageOS)): the platform and build tree.
- [The Android Open Source Project](https://source.android.com): the framework, the Kotlin compiler and the
  Jetpack Compose and AndroidX prebuilts it is built with.
- [JSch](https://github.com/mwiede/jsch) (mwiede's maintained fork of JCraft's JSch, BSD-style license): the SFTP
  client of the network shares.
- [Apache Commons Net](https://commons.apache.org/proper/commons-net/) (Apache-2.0): the FTP and FTPS client.
- [ksmbd-tools](https://github.com/cifsd-team/ksmbd-tools) by Namjae Jeon and contributors (GPL-2.0), with the Linux
  kernel's ksmbd: the SMB server of Sharing folders, run by `pc-sharesd` as a separate program from our fork
  (`external/ksmbd-tools`); [GLib](https://gitlab.gnome.org/GNOME/glib) (LGPL-2.1-or-later), which it needs.
- [wsdd](https://github.com/christgau/wsdd) (MIT) and the WS-Discovery and Devices Profile specifications: the
  reference for the messages Windows expects; `Discovery` is our own code.
- [GNOME Files (Nautilus)](https://apps.gnome.org/Nautilus/): the behavior and layout reference; no code or
  assets were taken from it.
- [freedesktop.org Trash specification](https://specifications.freedesktop.org/trash-spec/latest/): the layout
  of the trash folders.

Thanks to everyone behind these projects. Files taken from them keep their original licenses and copyright notices.
