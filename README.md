# Torrent Cast

Torrent Cast plays a video from an Android tablet, phone or Chromebook on the TV, and steers the TV from the
same screen. The video can be a torrent, which starts on the TV while it is still downloading, a link, or a
file on the device. It works with a TV or box that takes Cast (a Chromecast, a Google TV, an Android TV) on
the same home network. Videos are played by the TV's own Cast player or, if you choose so, by Kodi on the TV.

It is a native app (Kotlin, Jetpack Compose, Material 3). What it says to the TV (the Cast protocol, the
Google TV remote, Kodi's remote control) is written out by hand in it. It has no account, no advertising and
no analytics, and there is no server of its own anywhere. The third-party parts besides Google's AndroidX
libraries are the torrent engine, libtorrent (through `libtorrent4j`); WireGuard's own library for Android
apps, for the built-in VPN; and a small FFmpeg (see [FFmpeg](#ffmpeg)).

Version 1.1, package `app.torrentcast`, Android 9 (API 28) and newer. The APK is under
[Releases](../../releases); see [Install](#install). 1.1 lays the screens out for phones and for windows of
any size; nothing else is changed from 1.0.

![The tablet layout](docs/screenshots/tablet-light.png)

More: [dark](docs/screenshots/tablet-dark.png), [a phone](docs/screenshots/phone-dark.png),
[the remote on a phone held sideways](docs/screenshots/phone-sideways.png).

## What is in it

| | |
|---|---|
| Find the TV | Looks for Cast devices on the home network; an address can be typed instead. |
| Cast | A YouTube link, a direct link to a video or sound file, or a file on the device (Browse…, or "Open with" from another app). A link can also be sent to the app with Share. |
| Player | The TV's own Cast player, or Kodi on the TV: one choice on the main screen. See [Two players](#two-players-cast-and-kodi). |
| Torrents | A magnet link (pasted, shared, or opened from a browser) or a `.torrent` file (picked with Browse…, or opened from another app) is downloaded to the device and starts on the TV while it is still coming in (see [how early](#two-players-cast-and-kodi)). The subtitle files inside the torrent are offered to the TV with it: a dozen at most, 5 MB each and 8 MB in all, those in your language first where a torrent holds more (they are waited for, for up to 5 seconds; one that arrives later is there the next time the video is played). One download at a time; nothing is shared once a download is complete. |
| Downloads | What has been downloaded: Play, Resume at where it was stopped, Add to the queue, Continue downloading for one that was cancelled, Delete (which also removes the copy that was converted for the TV, where there is one). While a download runs, Play in its box puts it on the TV again from what is here, after it was stopped there or did not get to play. Downloads are removed 5 days after they were last used (changeable, or never; a shorter time takes effect when the app is next started, or when a download ends). |
| VPN | A VPN of its own from a WireGuard file, for this app only, or the one a VPN app has connected; a torrent never goes on without the one it started with. See [Torrents and the VPN](#torrents-and-the-vpn). |
| Subtitles | Text subtitles inside the video are listed and can be shown; the ones in your language come on by themselves (Settings → Subtitles and sound). A subtitle file (`.srt`, `.vtt`, `.ass`/`.ssa`, 5 MB at most) can be added to what is playing. One that was not saved as Unicode is read in the older code page of its language (the language its name gives, else yours from Settings): Cyrillic, Central European, Greek, Turkish, Hebrew, Arabic, Thai, Vietnamese, Chinese, Japanese or Korean, and Western European for every other. With Kodi as the player, the menu lists Kodi's own tracks. |
| Sound | For the Cast player, a video with sound it does not play (DTS, TrueHD and the like), or in a kind of file it does not take (`.avi`, `.ts`), is given other sound or repacked before it is cast; the picture is copied untouched. A TV that refuses AAC surround sound gets stereo: the app finds that out by itself and keeps to it until it is closed, and a switch under Settings → Subtitles and sound makes it lasting for that TV. Kodi plays these as they are. A video with several sound tracks has a Sound menu, with either player. A TV's Cast player starts the first sound track it can play, whatever the file marks as its main one: a video whose main track is not its first is written anew with that track alone before it is cast. |
| Now playing | Title, position, seek, 30 seconds back and forward, play/pause, stop, volume and mute. |
| Queue | Add, reorder, play now, remove; the next one starts when a video ends. Stop holds the queue until Next. |
| Remote | For a Google TV / Android TV: pair once with the code the TV shows, then arrows, OK, Back, Home, Menu, Power, Input, Settings, volume, typing into the TV's text box, Open in TV app, Wake TV. |
| Keyboard | With a keyboard attached, the arrow keys, Enter, Backspace, Esc, Space, + − and M steer the TV. |
| Background | While the TV is fetching a file from the device, a queue is waiting, or a torrent is downloading, a notification keeps the app going, with Play/Pause, Stop and Next, or the download's progress and Cancel. |

The screens are laid out for the window the app has, whatever the device, and again when the window
changes (a device turned, a screen shared with another app, a Chromebook's window made smaller):

| The window | How it is laid out |
|---|---|
| Narrower than 600 dp: a phone held upright | One pane, with Cast, Remote, Downloads and Settings along the bottom. |
| From 600 dp wide: a small tablet, a tablet held upright | One pane in the middle, no wider than 720 dp, with the four at the left. |
| From 840 dp wide: a tablet held sideways, a Chromebook | Casting and the remote side by side, with TV, Downloads and Settings at the left. |
| Lower than 480 dp, whatever its width: a phone held sideways | One pane. The four are at the left where the window is 480 dp wide or more. On Remote, the keys come first, with the arrows beside the rows of keys or, where there is room, between them. |

Inside a box, a row that has no room is set out otherwise: buttons go one under the other or on a second
line, a queue entry's buttons go under its name, and the keys under Now playing get smaller. Letters set
larger in Android's settings count for that; the words under icons grow with them up to 1.3 times and no
further. The sizes are the window's, in dp, so a device set to show more on its display gets the layout
there is room for. What a pane holds stays when a phone is turned. Light and dark follow the system.

## Install

Download `TorrentCast-1.1.apk` from [Releases](../../releases). It is for ARM processors, 64-bit and 32-bit,
which is what Android tablets and phones have.

**An Android tablet or phone:** open the APK on the device from the Files app (Android asks once to allow
installing from there). Or, with USB debugging on and the device plugged in to a computer that has Android's
platform tools:

```
adb install -r TorrentCast-1.1.apk
```

**A Chromebook:** an APK that is not from the Play Store needs ADB debugging for Android apps switched on
(Settings → Linux development environment → Develop Android apps), then `adb install` from the Linux
terminal. Turning that switch off again resets the Chromebook, so read Google's page on it first. On an Intel
or AMD Chromebook the APK from Releases says that torrents do not work on the device, and everything else
still does; a build of your own with `-PwithEmulator` (see [Building it](#building-it)) has them.

**The signing key.** The APK from Releases is signed with a key made for Torrent Cast alone; the release
notes give the SHA-256 of its certificate, and `apksigner verify --print-certs TorrentCast-1.1.apk` shows the
one an APK carries. Android puts an update over the app only when both are signed with the same key: a later
APK from Releases goes over an earlier one, but a build of your own does not go over one from Releases, nor
the other way round. Uninstall first then, which also removes the app's settings and downloads.

## First steps

1. Have the device and the TV on the same home network, and open the app. On Android 17 and later it asks,
   after a word about why, to reach devices on the local network: that is how the TV is found and talked to.
2. Press **Find…** and choose the TV, or type its address.
3. Paste a link (a magnet link too), or choose a file with **Browse…**, and press **Cast to TV**. With Kodi
   chosen as the player the button reads **Play in Kodi**.
4. For a Google TV or Android TV, press **Pair…** once and type the code the TV shows. That gives the remote,
   "Open in TV app" and Wake TV, and lets the app start Kodi.

The first time something goes on in the background (a file being served to the TV, a download), Android 13
and later ask whether the app may show notifications: those are the controls while something plays. Without
them everything still works, as long as the app is on the screen.

## Two players: Cast and Kodi

"Play with: Cast | Kodi" on the main screen (and under Settings, Player on the TV) chooses the player on the
TV that videos are given to. It holds for whatever is played next; what is on stays where it is.

| | Cast (the TV's own player) | Kodi (an app on the TV) |
|---|---|---|
| A torrent starts | once its first 16 MB or more and its last 4 MB are here, and it has been looked into | as soon as its first part is here |
| Sound, or a kind of file, the player does not take | converted on this device first | played as it is |
| Subtitles and sound tracks inside the video | subtitles are read out of the video on this device; another sound track means the video is prepared again | chosen from the same two menus, at once |
| A torrent's own subtitle files, and "Choose a subtitle file…" | yes | yes |
| Skipping, play/pause, stop, the queue, "Resume at" | yes | yes |
| A YouTube link | the TV's YouTube app | the TV's YouTube app |

The path is the same for both: torrent, this device, TV. A video on this device comes from the small server
inside this app, which only the TV may fetch from; a link to a video elsewhere is given to Kodi as it is.

**How early a torrent starts.** A torrent's video is fetched in the order a player needs it: its first part
before anything else, then its end (a player looks there for where everything is), then the rest from the
start. Kodi is given it with that first part. The Cast player is given it when its first 16 MB (or a 150th
of it, where that is more) and its last 4 MB are here: 2% of a 1 GB film, 6% of a 350 MB episode. A video
whose sound has to be converted starts a little later: its first 5% has to be here where that is more than
those 16 MB, and the TV is given it once 20 seconds of it (or 16 MB) have been converted. Measured with a 1
GB film and one seeder on the same PC that sent 8 MB a second: the first part was here half a second after
the video was chosen, and the film could go to the Cast player after 3 seconds, with 2.2% of it downloaded
(a unit test holds this under 5%). With real people sharing a torrent, it is they who set the pace.

### Setting up Kodi

1. Install Kodi on the TV from the Play Store.
2. In Kodi: Settings, Services, Control. Switch on "Allow remote control via HTTP" and give it a user name
   and a password. Use a password that is used nowhere else (see
   [Privacy and security](#privacy-and-security)), and leave "Allow remote control from applications on
   other systems" off: the app does not use it.
3. In the app: Settings, Player on the TV, Kodi. Enter Kodi's port, user name and password, press Save, then
   "Check Kodi". They are saved for the TV that is chosen at that moment, and are sent to no other: after
   another TV is chosen, the box says so, and Save keeps them for that one.
4. Pair the app's remote with the TV (Pair…), so that the app can start Kodi and bring it to the front. It
   does that with Kodi's own link, `kodi://launch`, sent the way "Open in TV app" sends a link; if Kodi
   still does not answer, the TV is asked for the app through the Play Store's link for it
   (`market://launch?id=org.xbmc.kodi`). Without the remote, Kodi has to be open on the TV already.

**Subtitles in Kodi.** With "subtitles on" in Settings, the ones in the chosen language come on when a video
starts, as with the Cast player: a subtitle file of the torrent in that language, else a track inside the
video. Nothing that Kodi itself shows is switched off. The tracks are named as Kodi lists them.

**Start-up times.** After each torrent start, by either player, Settings, Player on the TV shows how long the
file list, the hand-over, the TV's first read and playing took, so that the same torrent can be tried both
ways.

## Torrents and the VPN

The app downloads the torrent you give it: it has no catalogue and no search, and what you download with it
is yours to answer for. A torrent goes through a VPN in one of two ways: the app's own, or the one a VPN app
has connected on the device. Android allows one VPN at a time, so it is one or the other.

### The app's own VPN

Settings → VPN for torrents → Add a WireGuard file… takes the `.conf` file of your VPN provider. Connect
asks Android's own "Connection request" question, once.

- **It carries Torrent Cast and nothing else.** The other apps on the device keep their normal connection;
  nothing has to be set up in a VPN app.
- **The home network is left out of it** (the addresses 10.x, 172.16–31.x, 192.168.x, 169.254.x and
  messages to "everyone here"), whatever the file says, so the TV is found and reached as before. The
  VPN's own name server is the one exception.
- **It can connect by itself** when a torrent starts and end with that download (a switch, on at first).
  With the switch off, the app asks, and "Connect the VPN and download" is one of the answers. If
  something ends that VPN while the download runs, the download pauses, and half a minute later the app
  connects it again, where it was the app that connected it for this download (one you connected yourself
  under Settings is yours to connect again: the download waits for it). Not when a VPN app has connected
  on the device in that time: Android allows one VPN
  at a time, so connecting its own would end that one. The download then goes on through that VPN if it
  counts (see below), and waits if it does not.
- **A file that does not send all of the internet through the VPN is refused:** one for reaching an office
  or a home, or one whose `AllowedIPs` leave addresses of the internet out. A torrent is tied to this
  connection by its address, and what is sent to an address the VPN has no route for would leave beside
  it. A VPN provider's file has `AllowedIPs = 0.0.0.0/0`; the home network's addresses need not be in it.
- **Both kinds of internet address go into it.** A file that names only IPv4 is given IPv6 as well: where
  the VPN's server carries none, a connection over IPv6 fails inside the tunnel, where Android would
  otherwise send it around the VPN, over your own connection.
- **A file without a name server** (`DNS =`) **is refused**, and so are one whose name server its
  `AllowedIPs` do not send through the VPN, and one with an MTU under 1280, which IPv6 cannot use: with any
  of these, Android would look names up, or send IPv6, outside the tunnel.
- The file holds your private key. It is copied into the app's private storage, is never shown or
  logged, is in no backup, and Remove deletes it.

It adds about 1.4 MB to the APK for each processor type.

### The guard, for either VPN

- **Which VPN counts.** One that is Torrent Cast's own way out and takes every address of the internet
  with it (the home network's addresses are no part of that). A VPN app that is set to leave Torrent Cast
  out of its tunnel (split tunnelling), one that only leads to an office or a home, one that keeps even a
  single address of the internet out of its tunnel, or one whose address another connection of the device
  has as well, does not count: the app goes on as if no VPN were connected, and asks.
- **A VPN that counts is connected:** the torrent's connections are tied to the VPN's own address, not just
  sent wherever Android routes them. If the VPN drops, the download pauses and says so, its connections
  are taken off the VPN's address at once, and it carries on when the VPN is back, also under a new
  address. It does not continue without it.
- **Nobody at home is taken for someone sharing the torrent.** While a torrent is tied to a VPN, an
  address that is not out on the internet (a home network's, this device's own) is not talked to as a
  peer, a tracker or a web seed, and nobody from there is let in: a VPN has no route for such addresses,
  so what is sent to one would leave by Wi-Fi. One thing is left: the torrent network's way-finding (DHT)
  can still send a question to such an address when another node names it. That question names the
  torrent and leaves by the home network, not the VPN. It gets as far as a device at home, or, where an
  internet provider uses such addresses inside its own network, one there.
- **None is connected:** the app connects its own if it has a file and may; otherwise it asks before it
  downloads: Cancel, "Download this once without", or "Always allow without" (Settings turns that off
  again). A download started without a VPN moves onto one that connects later, and is guarded from then on.
- **A VPN app is connected, but does not count:** the app does not connect its own by itself then, because
  that would end the other VPN for the whole device. It asks instead, and the question says so, as does
  the VPN line in Settings.
- **The TV is not behind the VPN.** Under the app's own VPN, its connections to the TV are tied to the
  Wi-Fi or Ethernet network. Under a VPN app Android does not let an app do that, so the app looks which
  way a connection to the TV went before it says anything over it: one that the VPN took is closed
  unused. Where the VPN app takes the home network's addresses into its tunnel, so that nothing answers
  at the TV's address at all, the app says that too, and not that the TV is off. A VPN app that leaves
  the home network out of its tunnel is all it takes; where it has a switch for that ("allow local
  network access", "allow LAN"), switch it on.

What the guard cannot tell, with a VPN app:

- **What the VPN does with the traffic.** An app that only filters traffic on the device (an ad blocker or
  a firewall made as a VPN) looks the same from outside as one that hides your address. With such an app
  switched on, a torrent shows your own address, and the guard does not know.
- **Where names are looked up.** The names of trackers, and of the entry points of the torrent network
  (DHT), are looked up the way Android looks up any name: through the VPN when the VPN takes all of the
  device's traffic, which is the usual setting. A VPN that names no name server leaves that to the network
  outside it: the app says so when a download starts on one.

One thing it can tell, and acts on: a VPN app that carries only one kind of internet address (IPv4 and not
IPv6, or the other way round) while the network outside it has the other. The torrent itself stays tied to
the VPN's address. A `.torrent` file behind a link would be fetched around the VPN, though, so that link is
refused, and the app asks for the torrent's magnet link instead.

None of this holds for the app's own VPN, which always carries Torrent Cast, with both kinds of address,
leads to the server of the file and uses the name server of the file.

The app's own VPN has been tried in an emulator with a made-up file, up to where a real server would have
to answer (see [How far it has been tested](#how-far-it-has-been-tested)). **Whichever VPN you use, try it
with something harmless first, and check the address other peers see.**

The app never asks the router to open a port and announces nothing on the home network. Downloads are kept
in the app's own storage (they do not appear in the Files app, and are removed with the app).

## What is not in it

- **Video pages of other sites.** YouTube links and direct links to a video work; a page of another site
  that only shows a video does not.
- **Converting the picture.** A video whose picture a Cast player does not show (old MPEG-4, 10-bit
  H.264) is cast as it is, with a warning: on a tablet, converting it would take longer than the film.
  Kodi plays them as they are.
- **For a torrent that is still downloading, with the Cast player:** subtitles inside its video, and
  another sound track, can be chosen once it has finished (subtitle files of the torrent work at once).
  A torrent whose sound has to be converted is converted as it arrives and starts on the TV when 5% of it
  is here, or a little more of a small video (see **How early a torrent starts** above); until all of it
  has arrived there is no skipping in it (the TV is sent one stream that grows),
  and one that is taken up again where it was stopped still waits for all of it. Such a conversion goes on
  until the download is complete, also after Stop: the converted video is then ready in Downloads. None of
  this holds for Kodi, which is given the file as it is.
- **Picture-based subtitles** (PGS, VobSub) are listed but cannot be shown by the Cast player.
- **An `.avi` with H.264 pictures stored out of order** (B-frames) cannot be made into a file the Cast
  player takes: an `.avi` gives its pictures no time stamps, and the app says so. Kodi plays it as it is.
- **A YouTube video and the queue.** When the TV's YouTube app goes on to a video of its own choosing
  after yours, the queue waits for it: press Next.
- **A video file whose description of itself is not believable** (thousands of tracks, a name without
  end) is not looked into: it is cast as it is, without the Subtitles and Sound menus. Of a video with more
  than 200 tracks the first 200 are listed.

## Privacy and security

The app talks to the TV over the home network. It reaches the internet only for a YouTube cast (YouTube's
own pairing service), to look at the headers of a link it is asked to cast, for a torrent it is asked to
download, and to connect its own VPN to the server your WireGuard file names. Nothing is collected, and
there is nowhere it could be sent to. The remote's pairing key,
Kodi's password and a WireGuard file you added stay in the app's private storage, and none of the app's
data goes into Android's backup or a device-to-device transfer. While the app's own VPN is connected, all
of that internet traffic goes through it.

- **Only a TV at home.** The app connects to a TV only at an address of a home network (10.x,
  172.16–31.x, 192.168.x, 169.254.x). An address out on the internet is refused, whether it was typed,
  found on the network or read from the app's own settings.
- **The remote only talks to the TV it was paired with.** Pairing records the TV's certificate; later
  connections are refused if another device answers at that address, and such a device is not shown this
  device's own certificate for the remote either: who is answering is asked first. The remote port's
  certificate is taken on the first connection after a pairing, at the paired address and within two
  minutes of it. "Forget the pairing" in Settings clears it.
- **A file is served only while it is being played**, under a link with a random part that is new each
  time, and only to the TV's address: anything else that asks, on the network or on this device, gets no
  answer, and neither does a VPN app on this device that has taken the TV's address for itself. (FFmpeg is
  given a video by a second such server, which answers this device alone and says "not found" without its
  own random part.) The Cast protocol itself is not authenticated, so anyone on the home network can still
  control the TV itself, as with any Cast sender; and a device there that passes itself off as the TV
  could fetch the video that is being played, or have its sound made stereo until the app is closed (only
  the switch in Settings makes that lasting).
- **A torrent's file is looked at before a player is given it as it is.** It is known as a video by the
  ending of its name, and its bytes come from strangers. Kodi tells from the bytes what it has been given,
  and a text that lists addresses (a playlist under a video's name) would have the TV fetch them over your
  home connection, which no VPN on this device hides. So a torrent's file goes to Kodi only if it begins
  the way a Matroska, MP4, AVI, MPEG, Flash or Windows Media video does, and holds no such list where it
  begins. The same is asked before the Cast player is given a torrent's file as it is (one that is
  converted first reaches the TV as this app wrote it). A real video that begins in an unusual way is
  turned away with the rest ("it does not begin as a video does"): please report one.
- **What comes from outside is cut to size before it is used.** Names and messages from a torrent, a TV,
  a link or another app are shortened and cleaned of what could mislead (line breaks, marks that turn the
  writing around) before they are shown or become a file's name. A torrent's files lie in a folder of
  their own, apart from what the app itself writes down about the download, so that no name in a torrent
  can stand in for that. A subtitle file is never passed on: the TV gets subtitles the app has written
  anew. Answers from the TV, from Kodi and from YouTube are held to a size and a time, and so is what
  FFmpeg writes when it converts a video or reads the subtitles out of one. What a torrent says about
  itself is held to a size (8 MB), and a `.torrent` file behind a link to a time as well (a minute); a
  magnet link whose torrent nobody shares is waited for until you cancel it.
- **A torrent is looked at before anything of it is made on this device.** One that names more than
  20,000 files, or folders more than 24 deep inside each other, is turned away. Until a video is chosen
  only its videos are wanted (files of 64 KB or more with a video's ending), and next to nothing of them
  is fetched; after that the chosen video and its subtitle files, and nothing else the torrent holds.
- **Another app on this device** can hand the app a link, a magnet link or a file (Share, "Open with").
  That only fills the box on the main screen: nothing is cast and nothing is downloaded until you press the
  button, and a torrent file is named as one there. What such a file is goes by the ending of its own
  name before the other app's word for it: a file with a video's name is played, never downloaded as a
  torrent, and one that turns out to be a list of addresses for a player to fetch (a streaming playlist)
  under another name is not given to a player. The buttons that let a torrent go without a VPN do not take
  a tap that comes through something another app has drawn over them, and say so; on Android 12 and later
  such windows are hidden while the question is open.
- **Kodi's remote control is the weak spot when Kodi is used.** It is Kodi's own: it listens on the TV for
  every device on the home network, and its password travels unencrypted there. Give it a password that is
  used nowhere else, and switch it off in Kodi when Kodi is no longer used with this app. What the app does
  on its side: it sends the password only to the TV it was saved for, only at a home address, and only over
  Wi-Fi or a cable network: never over a VPN, its own or another app's, and never over mobile data. Without
  Wi-Fi it says so and sends nothing. The connection is tied to the Wi-Fi or cable network the TV is on;
  under a VPN app Android does not always allow that, and a tie does not hold against a VPN app that has
  taken the TV's address for itself. So the app looks which way every such connection went before the
  password is sent, and sends nothing over one that did not leave by Wi-Fi or a cable network. What answers
  there is not trusted to be Kodi: an answer is held to a size and a time. The password is kept unencrypted
  in the app's private storage, like the app's other settings.
- **A link is given to Kodi as it is** (a web link only), and Kodi opens what it finds there, a playlist's
  entries included. Play links you trust, as with any player.
- **A torrent shows your internet address to everyone else sharing it**, as with any torrent program:
  the VPN's address when one is connected (see [Torrents and the VPN](#torrents-and-the-vpn)), your own
  otherwise, which is why the app asks first. While a download runs, the parts that have arrived are
  shared with others, as the protocol expects; when it is complete the sharing ends.
- **The lock screen.** The notification is marked as private: where the device is set to hide sensitive
  notifications on its lock screen, that screen shows only that something is playing on the TV, not its
  title and not which TV. Where the device shows everything there (Android's setting as it comes), it
  shows this notification in full too, as it does every app's.

Two parts of the app read what strangers send, and are not this project's own code: libtorrent (what other
people in a torrent send) and FFmpeg (the insides of a video file). A flaw in either would be a flaw here.
FFmpeg is built without any video decoder, runs as a program of its own, and is given the video through
the app's own server only. Both are the versions named under [Licences and credits](#licences-and-credits).

Found a hole? Open an issue; for one that should not be public yet, use "Report a vulnerability" under the
repository's Security tab.

## How far it has been tested

**Version 1.1** changes how the screens are laid out and nothing else: what the app says to a TV, torrents,
the VPN and the app's server are those of 1.0, and what is said of 1.0 below holds for them as it stood. The
layouts were tried in an emulator alone, one Android 17 tablet whose display was set to other sizes, against
the stand-in TV. **1.1 has not been run on a real phone, tablet, Chromebook or TV.**

Tried there, with test builds while the layouts were written:

- displays of 320 × 569, 360 × 640 and 412 × 915 dp (phones held upright), 640 × 360 and 915 × 412 (held
  sideways), 600 × 960 and 800 × 1280 (tablets held upright) and 1280 × 800 (a tablet held sideways), the
  app going from one to the next while it ran
- on each: the four destinations at the bottom or at the left; the TV's box, Send to the TV and Now playing
  with a link playing on the stand-in TV; the remote's keys in one block, beside the arrows (640 × 360) and
  at both sides of them (915 × 412)
- a queue of two behind the video that played, one with a long name: on a phone its buttons under the name
- Settings on the narrowest and the widest display, and on a phone held sideways
- the Find dialog and the "Download without a VPN?" question on the low displays, which have no room for
  all of their words: both can be moved up and down, and the question's buttons stand side by side there
- letters set to 1.3 times their size, on the 360 × 640 display: Cast, Remote and Settings

Then the kind of file that is under Releases, built from this code and signed with the same key, was run
there three times while the last corrections (the next paragraph) went in. Before them: the first-run
questions, a TV chosen by its address, a link cast, and the screens at 360 × 640, 640 × 360 and 1280 × 800.
With all but the last of them: a phone turned both ways with its keyboard up, which kept what had been
typed into the remote's box and where the pane stood. With all of them, and no TV chosen: the screens at
360 × 640, 640 × 360, 915 × 412 and 1280 × 800, and letters at twice their size on the remote and the
destinations' names, upright and sideways.

The last corrections came from reading the changes through once more. The panes stand at one place in the
layout whichever way a phone is held (before, turning it built the pane anew: it began at its top again,
and text typed and not yet sent was gone). A key's words go on two lines where one has no room. The words
under icons stop growing at 1.3 times: at twice their size "Po…" was left of Power.

A fault was found on the way and corrected. After a display is set to show more or less (Android's "display
size": the same pixels, counted as other dp), the layout was chosen for the display as it had been before
the change: two panes could stand squeezed into a phone's width until the next change. 1.0 reads the width
in the same way and must have the fault too; that was not tried.

Not tried, besides any real device:

- a phone's cut-out and rounded corners (the app keeps clear of what Android reports for them), a foldable,
  two apps sharing a screen, a Chromebook's window as it is made smaller. For windows like these the rules
  are tested as rules (the unit tests name window sizes and the layout each gets), not seen on a screen
- Downloads with downloads in it on a narrow screen, and the pairing dialog on a low one: a download's
  buttons go under its words, and the dialog can be moved up and down, as elsewhere; neither was looked at
- letters at twice their size anywhere but on the remote and the destinations' names

Known and left as in 1.0: a tablet turned between one pane and two builds its panes anew, so text typed
into the remote's box and not yet sent is gone then. On a phone held sideways with its keyboard up there is
room for little more than the box that is typed into.

Torrent Cast 1.0 is the first public release of an app that was written and tried in private before. Most of
the testing was done in an emulator, with stand-ins for the TV. The last changes before this release, a
security review of everything the app takes from the network, from a torrent and from other apps, and a new
order in which a torrent's video is fetched, went through the unit tests and four short runs in an emulator,
and through nothing else: **they have not been tried on a real TV.**

Tested in an emulator (an Android 17 tablet) against a stand-in for the TV, a script on the PC that speaks
the Cast protocol (it is not part of this repository), before those last changes:

- first-run permission flow; finding devices; choosing a TV by address
- casting a link; casting a picked file (the TV's range requests are answered byte for byte); adding a
  subtitle file; the queue carrying on by itself; Stop, Next, pause, seek, volume, mute
- the notification, the foreground service, the wake and Wi-Fi locks
- reconnecting after the app or the TV restarts; the message when the TV disappears mid-cast
- the network dropping and coming back while a file plays: the file is still served afterwards, and the
  server closes when the video really ends
- a cast that fails while a file is playing leaves that file playing and served
- the file link's secret part: the server answers 404 without it
- wide and narrow layouts, light and dark
- torrents, against a seeder on the same PC (`tools\seed.ps1`): a magnet link opened from outside the app;
  the "Download without a VPN?" question; the film chosen by itself among a film, a sample and a text file;
  progress; the hand-over to the TV while downloading, with the torrent's subtitle file switched on; a part
  from the end of the file fetched through the app's server and compared byte for byte; completion; Resume
  at, Play from the start and Delete (refused while it is on the TV); Cancel and Continue downloading; the
  notification with the download's progress
- the app's own VPN, with a made-up WireGuard file (no server behind it): adding the file through
  Android's picker; Android's consent question; the tunnel coming up for the app alone, with the home
  network outside it and the stand-in TV still reached and still fetching a file from the device; Connect
  and Disconnect; a torrent connecting it by itself and ending it when cancelled; the VPN ended from
  Android's own settings during a download, and brought back by the app; the "Connect the VPN and
  download" answer; Remove; a file with a bad key, a file for a private network only, and a file that is
  not a WireGuard file, each refused with its reason
- FFmpeg, with small made-up videos picked on the device: the subtitle tracks inside a video listed, the
  English one read out and switched on from the start, and all of them served as WebVTT; the Sound menu,
  and a video written anew with the other sound track and carried on from where it was; DTS 5.1 turned
  into AC-3 5.1 with the picture copied; an `.avi` repacked; a video with AAC 5.1 that the stand-in TV was
  made to refuse, cast once more as stereo and the TV remembered; a torrent with DTS sound converted as it
  arrived: the download line saying so, the hand-over to the TV at 5%, playing a few seconds later while
  the rest came in, a skip refused with its reason until all of it was there, and the same skip casting
  the finished file at the right place afterwards; that growing stream played in a desktop Chromium
  browser, with picture and sound and the film's full length shown
- a torrent arriving in order: its start and its end first, so that it can be handed to the TV long before
  it is complete (also a unit test)
- the queue against both kinds of TV, one that goes on naming a video that has ended and one that forgets
  it at once: the next video is loaded once, and after the last one nothing is; the TV switched off while
  a video played (said at once, and a button pressed then is answered at once), and on again (found again
  by itself, with nothing sent to it a second time)
- a film's start arriving first when most of those who have it are slow: one fast seeder and six that send
  a few kilobytes a second, all on one PC, with a 400 MB film (6% of it is the least that can do): the film
  was ready for the TV at 6 to 10% downloaded (four runs). In the emulator, with one seeder, a film that
  is converted as it arrives was playing 20 seconds after Cast to TV was pressed, at 7%
- Kodi as the player, against a stand-in on the PC that answers the way Kodi's remote control does (no real
  Kodi was in it): the choice on the main screen and in Settings; a link played, replaced by another, and
  stopped; subtitles and a sound track chosen from the two menus; skipping and pause; the queue going on
  when a video had played out; the next video going to the Cast player again; Kodi reached over a connection
  tied to the Wi-Fi network

Against Google's own Cast receiver (a Google TV emulator): connecting, the receiver's status, starting the
media receiver and loading a video were accepted. Playback itself could not be watched there: that emulator
crashes when it decodes video.

The 1.0 build went through four short runs in an emulator with Android 17 while it was being corrected,
each against the same stand-in TV, and each with the build as it stood then.

**The fourth and last run, with the code as it is released** (a test build of it), side by side with a
build from before the security review, with a seeder on the same PC:

- the first-run questions; a TV chosen by its address; a magnet link opened from outside the app; the
  "Download without a VPN?" question, and the one about notifications
- a 1 GB film cast while it downloaded, to its end. A megabyte of it was fetched through the app's server
  every two seconds, as the TV would, during the download and for almost three minutes after it: 185
  times, and every answer was whole. 100 MB from its middle fetched afterwards; Stop; Delete

What the security review cost in speed, measured in that run: nothing that one run could tell apart.

| | Before the review | 1.0 |
|---|---|---|
| The app's start, to its first screen | 7.0 s | 7.2 s |
| The film given to the Cast player, after the question was answered | 15.8 s, at 2% | 16.3 s, at 2% |
| All of the film downloaded | 3 min 39 s | 3 min 37 s |
| Processor use while it downloaded | 1.4 of 4 cores | 1.4 of 4 cores |
| Memory early in the download, and at rest afterwards | 289 MB, 101 MB | 282 MB, 102 MB |
| The app's server, a megabyte while the film downloaded | 0.66 s | 0.67 s |
| The app's server, the finished film | 6.7 MB a second | 6.9 MB a second |
| Frames drawn late while the screens were swiped through | 7% | 9% |

The seconds are the emulator's, and a test build's, which starts slowly there: they say that the two
builds are alike, not how fast the app is on a tablet. Nothing came into the emulator faster than 5 MB a
second. While a film downloads, Android's figure for the app's memory grows with it, to about 1 GB for
this film, and falls back when the download is done (seen with 1.0; both builds have the same torrent
engine): the engine maps the file it writes into memory, and Android counts those pages, which are the
film's own and can be given up, with the app.

**The third run,** with the kind of build that is released, before a last few small corrections (when the
remote's connection counts as silent, the two permission questions, where a picture's link goes while Kodi
is chosen, 127.x.x.x no longer taken for a TV's address), against a stand-in for Kodi's remote control as
well, and a seeder on the same PC:

- the first-run questions; a TV chosen by its address; Kodi's port, user name and password saved, and Check
  Kodi answered; Settings with its switch for stereo sound (shown there; not tried against a TV)
- a file picked with Browse… and cast; the question about notifications; Stop
- a magnet link opened from outside the app, which only filled the box; the "Download without a VPN?"
  question
- a torrent handed to the TV while it downloaded, with its subtitle file; the start of the file fetched
  through the app's server as the TV would and compared byte for byte; the subtitles served as WebVTT; a 404
  with a wrong secret part in the link; Downloads; Delete refused while the film was on the TV, and done
  after Stop
- **how early a big film starts:** a 1 GB film from one seeder was given to the Cast player with 2% of it
  downloaded, 16 to 18 seconds after the question was answered, 6 of which went by before the torrent's
  description had arrived; Kodi was given it after 11 seconds, with its first part. The seconds are the
  emulator's, where nothing came in faster than 5 MB a second; the share is what the app goes by
- **the app's own VPN** from a made-up file in the form a provider gives out (everything through the VPN,
  its name server reached through it): taken and connected; read from Android's own routing, the internet's
  addresses going into the VPN and the home network's staying outside it; the link to the TV made anew,
  and Kodi answered, while it was on; Disconnect; Remove, after its question

**The second run,** before the review's last round of corrections and the new order of fetching, against a
stand-in for Kodi's remote control and a stand-in VPN app made for the run, whose tunnel leads nowhere:

- a TV chosen by its address; Kodi's port, user name and password saved, and Check Kodi answered
- **a VPN app that leaves the home network out of its tunnel:** the link to the TV made anew under it, and
  Kodi answered
- **a VPN app that takes everything:** the Cast line and Check Kodi both said that a VPN app carries off
  what is sent to the TV; nothing arrived at the stand-in for Kodi, its password included
- **a VPN app that leaves Torrent Cast out:** the question before a torrent said so
- **no VPN:** the question; a torrent handed to the TV while it downloaded, with its subtitles; the start
  of the file fetched through the app's server as the TV would and compared byte for byte; stop;
  Downloads, and Delete
- **the app's own VPN** from a made-up file: the link to the TV made anew, and Kodi answered, while it was
  on; a torrent found nobody through it, with its seeder one step away outside it

**The first run,** before the review's last two rounds of corrections:

- the word about the home network and Android's question after it; a TV chosen by its address
- the app's own VPN from a made-up WireGuard file that names IPv4 only: Android's question, and then, read
  from Android's own routing, the app's IPv4 and IPv6 going into the VPN, the TV's address and another
  app's traffic staying outside it, and the file's name server set; the VPN connected by itself for a
  torrent, which found nobody (the made-up server answers nothing) and ended with the download; the file
  removed
- a magnet link opened from outside the app, which only filled the box; the "Download without a VPN?"
  question, and the one about notifications the first time something went on in the background
- a torrent handed to the TV while it downloaded, with its subtitle file switched on; the start and the end
  of the file fetched through the app's server as the TV would and compared byte for byte, the subtitles
  served as WebVTT, a 404 without the link's secret part or with a wrong one, and no answer at all to the
  device itself; pause, play and stop, and the link dead after Stop
- Downloads listing the film with where it was stopped, and Delete
- a torrent whose "video" was made-up bytes: downloaded, not handed to the TV, and the reason said
- Play in the Downloading box after a stop, which put the film on again where it had been stopped
- a download turned away for want of room on the device

**With a build from before the security review's changes,** in the same way: a link cast; the Licences
screen; the notification, and what the lock screen is given of it; the Wi-Fi lock; Kodi's user name and
password held back after another TV was chosen.

**On real hardware,** on one Android tablet with one Google TV, in use and not as a test, with builds
from before those last changes: casting; torrents behind a VPN app that start on the TV while they
download; and torrents played by Kodi, with the position, play/pause, skipping and stop.

**Not yet tested on real hardware, or known from use only and not from a test:**

- **The layouts of 1.1,** on any device: see the top of this part.
- **Everything the security review changed:** the stricter checks of addresses, names and answers, the
  subtitles written anew, the server that answers the TV alone, Kodi's password kept for one TV, the
  settings written in one piece, the permission questions, the look at how a torrent's file begins, both
  kinds of address in the app's own VPN, the taps that are not taken through another app's window, the
  limit on what a conversion may write, the stricter rules for which VPN counts and which WireGuard file is
  taken, the addresses a torrent may not turn to while a VPN is expected, and the older code pages of
  subtitle files. A rule that is too strict would show as a TV, a subtitle file, a video or a VPN file
  that is refused for no good reason, as a VPN app that is not taken for one (the question "Download
  without a VPN?" although one is on), or as a conversion that is stopped: please report it.
- **What a real TV and a real Kodi do** where the app goes by what their source code says: that Kodi takes
  a file for what its first bytes say (the reason for the look at a torrent's file), that a TV's Cast
  player starts the first sound track it can play, and that Kodi answers "play" and "pause" said outright
  as its documentation has it.
- **Kodi, beyond torrents:** files and links in Kodi; the two menus with Kodi's own track names; a
  torrent's subtitle files and "Choose a subtitle file…" (whether Kodi shows a file as soon as it is given
  one is taken for granted, not seen); the queue going on after Kodi; the connection to Kodi tied to Wi-Fi;
  and how long Kodi waits for a slow first part before it gives up.
- **Pairing and the remote keys.** The bytes are checked against those of `androidtvremote2` (see the unit
  tests) and the conversation against a scripted TV; on a real TV they have not been put through a test.
  That includes the check of the TV's certificate (see [Privacy and security](#privacy-and-security)): if a
  paired TV is refused as "not the one this device was paired with", that check is the first place to look.
- **YouTube casting** (needs a real TV's YouTube app).
- **The app's own VPN with a real provider's file:** whether the file passes the app's checks (a made-up
  one in a provider's form does), the server answering, a torrent's traffic really leaving through it, the
  VPN's name server, and what happens when the connection to the server is lost.
- **A real VPN app:** the pause when the VPN drops and the move to a new VPN address (the stand-in VPN
  app of the emulator run leads nowhere, so no torrent went through it); and what each VPN app does with
  the home network's addresses, on which reaching the TV depends. The stand-in stood for three settings
  of such an app, in the second run; the rule for which VPN counts was made stricter after it and has
  gone through the unit tests alone. A real VPN app has not been tried with this build.
- **Torrents on a real swarm** have been used, not measured: finding peers through DHT and trackers, many
  peers at once, and files of several gigabytes. How early a film starts, also when one slow peer holds a
  part of its beginning, was measured with seeders on one PC only.
- **A real TV playing a torrent that is converted as it arrives.** The TV is sent a stream without a
  length that grows; a desktop Chromium browser plays it, a TV's own player has not been tried. If the
  download is slower than the film plays, the TV waits for more of it.
- **FFmpeg on a real device.** It was tested in the emulator only (x86-64), not in its ARM builds, which
  are the ones in the APK. Untried too: a film of several gigabytes (how long reading its subtitles and
  converting its sound take on a tablet), and a real TV refusing AAC surround sound.
- **A 32-bit ARM device.** The torrent engine's 32-bit part is in the APK but has never run.
- **A Chromebook.** Android apps on ChromeOS can be shown another address than the Chromebook's real one.
  The app tries to find the right one; if files do not start on the TV, type the Chromebook's Wi-Fi address
  under Settings → This device.

## Building it

Needs Android Studio, for its Java and the Android SDK. On Windows, from this folder:

```powershell
.\build.ps1
```

`build.ps1` runs Gradle with the Java that comes with Android Studio; on another system, run `./gradlew`
with the same task names. The APK is `app\build\outputs\apk\debug\app-debug.apk` (about 65 MB: it is not
shrunk, and carries the torrent engine for emulators too). The one to install on a device is the shrunk
build, about 22 MB, of which 12 MB is the torrent engine, 4 MB FFmpeg and 3 MB the VPN engine, each for
64-bit and 32-bit ARM:

```powershell
.\build.ps1 assembleRelease
```

It is `app\build\outputs\apk\release\app-release.apk`. Add `-PwithEmulator` to put the emulator's (x86-64)
torrent and VPN engines and FFmpeg into it as well; an Intel or AMD Chromebook needs that build too.

**Signing.** No key is in this repository. A release build signs with a key of yours when it is told where
that is:

```powershell
.\build.ps1 assembleRelease "-PtorrentCastSigning=C:\keys\torrent-cast.properties"
```

The file names the key store (`storeFile`, a full path), `storePassword`, `keyAlias` and `keyPassword`, one
per line as `name=value`. Keep it, and the key store, outside the repository. Without the option, a release
build is signed with the debug key of the computer it is built on, like the debug build: good for trying it,
but see [Install](#install) for what that means for updates.

### FFmpeg

`tools/build-ffmpeg.sh` builds FFmpeg 9.1 from ffmpeg.org's source with Google's Android NDK, with little
more than the app uses: reading Matroska, MP4, AVI and MPEG files, the sound decoders, the AAC and AC-3
encoders, text subtitles to WebVTT (and its readers of three kinds of subtitle file, which the app does not
let it use: those it converts itself). No video decoder or encoder, no library from elsewhere (zlib, for
packed subtitle tracks, is Android's own), nothing GPL: it is under the LGPL, version 2.1 or later, and the
script is the record of how it was built. The result, about 4 MB per processor type (a little over 2 MB
packed), is in `app/src/main/jniLibs/` and is part of the repository, so building the app needs neither the
NDK nor the script. The source it was built from, `ffmpeg-9.1.tar.xz`, is attached to the release beside the
APK.

To build it again: put the NDK (r30) in `.native/android-ndk-r30` and `ffmpeg-9.1.tar.xz` in `.native/dl`
(the script checks that it is the file it was written for), then run the script from Git Bash or on Linux.
It needs no compiler for the computer itself.

FFmpeg and ffprobe run as programs of their own. They are given the video over this device's own address
(127.0.0.1) only, are told to read nothing else, and only as a video file. A converted video is about as
large as the original. A conversion that writes far more than that is stopped (a file can be made so that
it would), and so is one that would leave the device with less than 128 MB of room. The last three
converted videos are kept, for as long as downloads are kept, in the app's own storage.

### Tests

```powershell
.\build.ps1 testDebugUnitTest
```

The unit tests (164 of them): protocol bytes against reference bytes made by other people's
implementations of the same protocols, `pychromecast` and `androidtvremote2` (`tools/vectors.py` prints
them); the Cast client and the remote against scripted peers; the media server; the subtitle converters; the
rules for links, addresses and names; which layout a window of a given size gets; the settings; the
downloads library; Kodi's remote control and a video
followed in it against a stand-in for Kodi inside the tests (`FakeKodi`); and the torrent engine against a
seeder inside the test itself over 127.0.0.1 (no DHT, no tracker). The torrent engine's test runs on Windows
only (it loads libtorrent's Windows library) and is skipped elsewhere. Nothing leaves the computer.

### In an emulator

Start an emulator with a tablet of Android 9 or newer (Android Studio → Device Manager) and install a build
made with `-PwithEmulator` (or the debug build). The screens, Settings and the app's own VPN up to its first
message to the server can be tried like that.

To try a torrent there, run `.\tools\seed.ps1` in another window and paste the magnet link it writes to
`magnet.txt` in the folder it names; `.\tools\seed.ps1 -Stop` ends it. The made-up film is not a video: its
download can be watched to its end, and the app then says that it does not begin as a video does, which is
what it says of any torrent's file that is not what its name claims. `-Film <a video>` shares a real video
in its place; playing that needs a TV.

Casting needs something that speaks Cast where the emulator can reach it. Google's TV emulator has no
remote service, so the remote can only be tried on a real TV.

### Where things are

```
app/src/main/java/app/torrentcast/
  Controller.kt        the controller: one per app, everything the screens show and do
  Downloads.kt         torrent downloads: the questions, the progress, the hand-over to the TV
  torrent/             the torrent engine (libtorrent), the library of what is on the device
  PlaybackService.kt   the notification and the locks while the TV needs this device
  MainActivity.kt      permissions, shared links and files, the hardware keyboard
  Text.kt              names from elsewhere, made fit to be shown
  cast/                Cast protocol, device search, link rules, YouTube
  remote/              Google TV remote: identity, pairing, connection, the TVs it knows
  tv/                  Kodi on the TV: its remote control (KodiClient), one video in it from start to
                       end (KodiPlayback)
  media/               the server the TV fetches files from; subtitle converters; VideoTools (runs
                       FFmpeg), VideoPlan (what a video needs), VideoStart (how a video begins)
  net/                 network helpers; Vpn (the guard), BuiltInVpn (the app's own VPN), TunnelRoutes
                       (what a VPN carries)
  proto/, data/        protobuf encoding, settings
  ui/                  the screens; Layout.kt has the rules for which layout a window gets
app/src/main/assets/   the licences the app shows
tools/                 build-ffmpeg.sh (with bin2c.sh), seed.ps1, vectors.py
```

## Licences and credits

Torrent Cast's own code is under the [MIT licence](LICENSE).

What is in the APK besides the app's own code:

| Part | What it is for | Licence | Source |
|---|---|---|---|
| libtorrent 2.1 | the torrent engine | BSD, 3-clause | [libtorrent.org](https://libtorrent.org) |
| libtorrent4j 2.1.0-39 | libtorrent for Java and Android; its library also holds Boost and OpenSSL | MIT | [github.com/aldenml/libtorrent4j](https://github.com/aldenml/libtorrent4j) |
| Boost | used by libtorrent | Boost Software License 1.0 | [boost.org](https://www.boost.org) |
| OpenSSL 3.5 | used by libtorrent | Apache License 2.0 | [openssl.org](https://www.openssl.org) |
| WireGuard's tunnel library for Android | the app's own VPN | Apache License 2.0 | [git.zx2c4.com/wireguard-android](https://git.zx2c4.com/wireguard-android/) |
| wireguard-go, with Go's runtime and libraries | the VPN engine inside that library | MIT; Go: BSD, 3-clause | [git.zx2c4.com/wireguard-go](https://git.zx2c4.com/wireguard-go/), [go.dev](https://go.dev) |
| FFmpeg 9.1 | subtitles, sound, repacking; see [FFmpeg](#ffmpeg) | LGPL, version 2.1 or later | `ffmpeg-9.1.tar.xz` from [ffmpeg.org/releases](https://ffmpeg.org/releases/), unchanged, built by `tools/build-ffmpeg.sh`; a copy is attached to the release |
| AndroidX, Jetpack Compose, Kotlin and kotlinx.coroutines, with the annotation libraries they bring | the app's framework | Apache License 2.0 | [android.googlesource.com](https://android.googlesource.com/platform/frameworks/support/), [github.com/JetBrains/kotlin](https://github.com/JetBrains/kotlin) |

Each licence in full is in [third-party-notices.txt](app/src/main/assets/third-party-notices.txt), which the
app carries and shows under Settings → About → Licences.

FFmpeg's libraries and its two programs are files of their own in the APK (`libavcodec.so`, `libavformat.so`,
`libavfilter.so`, `libavutil.so`, `libswresample.so`, `libffmpeg.so` and `libffprobe.so` under
`lib/<processor>/`), which the app only starts as programs, so they can be replaced by a build of your own
from the same script.

Torrent Cast is not affiliated with Google, YouTube, the Kodi project or WireGuard; their names are used
here to say what the app works with. "WireGuard" is a registered trademark of Jason A. Donenfeld.
