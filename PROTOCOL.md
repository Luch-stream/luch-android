# Luch protocol

Luch pushes a screen, a window, a video or photos from a computer (the *sender*) to a TV or projector (the
*receiver*), the way AirPlay and Cast do: the receiver is always on and announces itself, the sender lists what it
finds and starts a session. v0 is discovery and the control channel in plain TCP; v1 is the same channel over TLS,
with pairing (section 3a) and sealed media (section 4). How it is kept safe, and why so, is in section 8.

The control messages that have a schema (`welcome`, `hello`, `display`, `start`, `error`, `screen_request`, `screen_answer`, `report_started`, `camera_start`, `camera_state`, `camera_set`, `calls`, `call_cmd`, `call_voice`, `calls_setup`, `calls_bt`) are written down exactly,
field by field, in [protocol/schema](protocol/schema) (JSON Schema, draft 2020-12): every implementation checks what it
sends against them, and reads what older versions sent (`protocol/legacy`). [protocol/README.md](protocol/README.md)
says how. Where this text and a schema differ, fix whichever is wrong in the same change.

## 1. Discovery

A sender finds receivers by itself, whatever the network: a ladder it climbs while nothing is found, each rung
saying what it tries. Everything found any way is checked with the real `hello` (section 3) before it is listed,
and joins the same list. A sender never sends anything through a VPN interface to find a receiver (section 2).

| Rung | Starts | Needs | Typical time to a receiver |
|---|---|---|---|
| 1a mDNS | at once | multicast on the LAN | < 1 s |
| 1b sweep of the subnet | at once, with 1a | unicast between devices | 0.1–2 s on a /24 |
| 1c Bluetooth LE | after 4 s with nothing (or when 1a and 1b both ended) | both in Bluetooth range, then unicast | 1–3 s |
| 1d sound | only when the person asks, after 1c | the TV's speaker and the sender's microphone in one room | 2 s per frame |
| 1e QR code | only when the person asks, with 1d | the sender's camera facing the TV | < 1 s once in view |

Sound and the camera need the person (the TV speaks when asked, the code is held up), and open the microphone and
the camera: a sender climbs to them only when its person asked it to look harder. luchd: `Find("all")`,
`luchctl find`, "Search harder" in GNOME; `Refresh` climbs 1a–1c by itself (docs/dbus.md).

### 1a. mDNS / DNS-SD

| Who | Service type | Port | TXT |
|---|---|---|---|
| Receiver | `_luch._tcp` | its plain control port (default 47800) | `v=0`, `id=<uuid>`, `name=<display name>`, `model=<model>`, `dec=avc,hevc`, `tls=<TLS port>` (default 47802) |
| Sender | `_luchsrc._tcp` | its control port (0 = not listening; still announced so receivers can list it) | `v=0`, `id=<uuid>`, `name=<host name>`, `ask=<TLS port>` when it takes a TV's request for its screen (4n) or its `report_started` (6d); `asks=report` when that port takes only `report_started` (absent: both) |

- `id` is a random UUID made once and kept; names may change, `id` doesn't.
- Both sides browse the other's type, so each can show who is around.
- `v` stays `0`: it is the plain port's version, which every sender speaks (older senders skip any other `v`). `tls`
  says that the receiver also speaks v1 there. Nothing in a TXT record is trusted: a sender that paired with a
  receiver id trusts only that receiver's certificate under it (section 3a), whatever mDNS says.

### 1b. Sweep of the subnet

For networks that drop multicast (hotel and guest Wi-Fi, some mesh systems), a receiver is still a TCP port. The
sender connects to port 47800 of every address of each LAN interface's subnet and says a probe hello where a
connection is accepted:

```
sender   → {"t":"hello","v":0,"id":"<uuid>","name":"<host>","app":"luchd/0.4","want":[],"probe":true}
receiver → {"t":"welcome",...,"probe":true}     the usual welcome
sender   → {"t":"bye"}
```

- A receiver answers a probe like any hello but keeps no session, shows nothing and runs no bench.
- Interfaces: up, running, not loopback and not point-to-point (tun, wg, ppp), and not by name a tunnel, a cellular
  link or a bridge of containers and virtual machines on this device. The names, one list on every platform (a name
  that starts with one of them): `tun`, `tap`, `wg`, `ppp`, `ipsec`, `utun`, `gif`, `stf`, `tailscale`, `zt`,
  `nordlynx`, `proton`, `docker`, `br-`, `veth`, `virbr`, `lxc`, `podman`, `vmnet`, `vboxnet`, `awdl`, `llw`,
  `anpi`, `rmnet`, `r_rmnet`, `rev_rmnet`, `v4-`, `clat`, `ccmni`, `pdp`, `seth_lte`, `wwan`, `epdg`, `dummy`, `sit`,
  `ip6tnl`, and the bridges of Kubernetes, LXD and Incus: `cni`, `flannel`, `cali`, `cilium`, `kube-`, `vxlan`,
  `weave`, `lxdbr`, `incusbr`.
  Windows has no such names; there an adapter is swept when it is up and of none of the types loopback (24),
  tunnel (131), PPP (23), virtual (53, WireGuard's and Wintun's) or mobile broadband (243, 244), and it has a
  gateway, is Wi-Fi (71) or holds 192.168.137.1 (Internet Connection Sharing's own address). Sockets are bound to
  the interface (section 2).
- **A hotspot is a LAN.** The interface a device serves its own hotspot or shared connection on is swept like any
  other, so a phone, a laptop or a Mac that is the hotspot finds receivers among its clients (a car's head unit on
  the phone's hotspot): Android's `ap0`, `swlan0`, `wlan1`, `softap0` (or `wlan0` itself), `rndis0`, `bt-pan`;
  NetworkManager's hotspot on `wlan0`; the Mac's Internet Sharing `bridge100`; Windows' Mobile Hotspot (a Wi-Fi
  Direct virtual adapter without a gateway, 192.168.137.1). Android does not list a hotspot among
  ConnectivityManager's networks: it is found by the interfaces themselves (`java.net.NetworkInterface`), and as no
  socket can be bound to it there, only its own address, it is not swept while a VPN is up (section 2). Every other
  interface's probes are bound to its network, and one whose network is cellular is never swept, whatever its
  name.
- Addresses: the whole subnet, but at most a /22 (1024 addresses) around the sender's own (a hotel's /16 is cut to
  where a DHCP server handing out addresses in order most likely put the TV too). Per interface, in this order:
  1. its **default gateway**, when it is on that subnet (even outside the /22) and not the sender's own address: on
     a hotspot's client the gateway is the device sharing it, which may be the receiver (or hold it), and Android
     puts its hotspot at a random address of a random /24 since Android 11 (`PrivateAddressCoordinator`), so
     "nearest first" would reach it last;
  2. neighbours the system already knows (its ARP table);
  3. the rest, nearest to the sender's own address first.

  With several interfaces, all their gateways go first, then all their neighbours, then the rest, interface by
  interface. luch-parity `spec/sweep.json` holds the cases (hotspot included, gateway first, VPN and cellular left
  out), the same on every sender.
- Bounds (at most): 128 connections in flight, 400 ms to connect, 2 s for the welcome, 20 s in all. A /24 with no host on most
  addresses takes about 1 s.
- A receiver found this way (or by 1c–1e) leaves the list when it stops answering at a later climb; mDNS has its
  own removal.
- Only senders sweep. A receiver lists senders by their `_luchsrc._tcp` announcement alone (1a): it does not
  sweep, nor ask its gateway's ask port (4n), which says nothing to anyone before a pinned TLS handshake and is
  not there at all on a phone (the Android sender takes no requests). A receiver on a phone's hotspot is found by
  the phone's sweep of its hotspot.

### 1c. Bluetooth LE

The receiver advertises its **card** (below) as manufacturer data, company id `0xFFFF` (the id the Bluetooth SIG
keeps for tests and for projects without one; the card's `Lu` magic tells it apart). No name, no pairing token:
flags (3 bytes) + manufacturer data (4 + 13) = 20 of the 31 bytes of a legacy advertisement, so it works on every
controller from Bluetooth 4.0. Non-connectable, unless the card carries the PSM of the "direct" channel (4m): then
4 + 15 = 22 bytes, and connectable. Once a second normally, ten times a second for 2 minutes after it heard a sender
looking.

The sender scans (BlueZ: `SetDiscoveryFilter` with `Transport=le`, `DuplicateData=true`; `StartDiscovery` for
12 s) and connects to each card's address and port as in 1b. Receivers heard are listed nearest first (strongest
RSSI). While it scans it advertises a "looking" card (kind 2: magic, kind, its id), non-connectable; a receiver
that hears one may tell its person ("A computer nearby is looking for a TV").

Android: advertising needs `BLUETOOTH_ADVERTISE` (a runtime permission, "Nearby devices", Android 12+) or
`BLUETOOTH`/`BLUETOOTH_ADMIN` (install time, before 12), Bluetooth on, and a controller with LE advertising
(`getBluetoothLeAdvertiser() != null`; many TVs before Android 8 have none). Listening for senders needs
`BLUETOOTH_SCAN` with `neverForLocation`, so only on Android 12+: before it, a scan needs the location permission,
which a TV app should not ask for. Without any of these the receiver goes on without Bluetooth.

### 1d. Sound

On its person's request ("Say the address by sound" on the TV) the receiver plays its card with the pairing token,
three times, 0.4 s apart. A sender listens on its microphone.

- 16-tone FSK, like ggwave: one tone of 16 per 40 ms symbol (4 bits), tone k at `base + 100·k` Hz, `base` = 17000 Hz
  (near-ultrasonic: 17.0–18.5 kHz, hardly heard by adults, carried by TV speakers and laptop microphones) or
  1800 Hz (an audible fallback for speakers that cut the top; senders listen for both). Every tone fades in and out
  over 2 ms, so symbol changes do not click. Peak at half full scale, at the TV's volume.
- A frame: the preamble (tones `0 15 3 12 6 9 1 14`, all different so that a window a symbol off matches nothing),
  then a Reed-Solomon codeword of `[len, payload...]` over GF(256) (polynomial 0x11d, first root α⁰, 8 parity bytes:
  4 wrong bytes are mended), each byte as two symbols, high nibble first. Payload at most 32 bytes.
- Receiving: Goertzel energies of the 16 tones over the middle three quarters of each symbol (Hann window); the
  preamble is searched on an eighth of a symbol and refined to 16 samples; each symbol's timing may move by 1/64 of a
  symbol to follow a sample clock that runs fast or slow; the length is the one whose codeword corrects and agrees.
- Proven in memory only (both sides' tests): 40 dB down with noise as loud as the signal, sample clocks 500 ppm apart
  (a cheap crystal is within 100), a 120 ms clap over three symbols, a steady whistle on a tone, 44.1 kHz output
  resampled to 48 kHz. Test vector: the card `4c75013f0c2a8ec0a80114bab80badf00d` is the tones
  `0f3c691e114c75013f0c2a8ec0a80114bab80badf00d1f8320c0e4ed937c`; `rs("Luch")` = `4c7563681c7c9b839d89732d`.

### 1e. QR code and the pairing token

The receiver's screen shows a QR code (byte mode, error correction H):
`luch://connect?host=<IPv4>&port=<port>&t=<token>`. A phone with Luch opens it; a computer reads it through its
camera, or a person passes it as text (luchd `AddReceiver`). Unknown parameters are ignored; `id=<8 hex>` may be
given and is then checked against the welcome.

`host` is an IPv4 address, or an IPv6 one in brackets as in a URL (RFC 3986): `host=[2001:db8::20]`,
`host=[fe80::1c2b:3cff:fe4d:5e6f]`. A receiver with an IPv4 address on its LAN puts that in; IPv6 only when it has
none (an IPv6-only network): a stable global or unique-local address, not a temporary one (RFC 4941), else its
link-local one. A zone (`%en0`, written `%25en0`) names an interface of the receiver, which means nothing
on the sender: a receiver never writes one, a reader drops it, and reaches a link-local address with the scope of its
own interface (section 2: the LAN it is on, each one in turn when it has several). Readers take an IPv6 address
without brackets too (`host=fe80::1`) and a person's `[2001:db8::20]:47800` as well as `192.168.1.20:47800`; a host
that is no address (a name) is refused. spec/addresses.json in luch-parity has the cases.

The **token** is 8 hex digits, random, kept in the receiver's memory only, shown in the QR code and said by sound,
never put on the air or the network by the receiver. A sender that has it puts it in its hello:

```
sender   → {"t":"hello",...,"token":"0badf00d"}
receiver → {"t":"welcome",...,"token":"ok"|"bad"}          no "token" when the hello had none
```

`ok` proves the sender saw this TV's screen or heard it: it is the right TV, not one at the same address. A probe
does not use the token up; a real hello does, and the receiver shows a new one. On the plain port a valid token
lets the sender in without the Allow on the TV (section 3a): it was in the room. Pairing over TLS still asks for its
code, whose rounds keep a man in the middle out; the token, said aloud and shown to everyone, does not.

### 1f. The card

What a receiver says about itself where there is no room for JSON (1c, 1d), big-endian:

| Bytes | Field |
|---|---|
| 0..2 | `Lu` (0x4c 0x75) |
| 2 | `v << 4 \| kind`: protocol version (0); kind 1 = a receiver, 2 = a sender looking |
| 3..7 | the first 4 bytes of the id (its first 8 hex digits, dashes left out) |
| 7..11 | IPv4 (receiver only) |
| 11..13 | control port (receiver only) |
| 13..15 | L2CAP PSM of the "direct" channel (Bluetooth only, 4m; 0 = none) |
| 13..17 | pairing token (sound only) |

The length tells the last two apart: 15 bytes carry a PSM, 17 a token; a sender that reads only the first 13 bytes
works as before. A card of another version, kind or magic is ignored; a receiver's card without an address too,
unless it has a PSM: a receiver with no usable LAN address sends `0.0.0.0` and port 0 with its PSM. The card has no
room for IPv6: a receiver on an IPv6-only network sends `0.0.0.0` too and is found by mDNS (1a) or its QR code
(1e). Test vector: id `0b6f1c2a-…`, IPv4 `0.0.0.0`, port 0, PSM `0x0080` → `4c 75 01 0b 6f 1c 2a 00 00 00 00 00 00 00 80`.

## 2. Networks with a VPN (must work without any setting)

A full-tunnel VPN puts the default route, and often multicast, into the tunnel. Luch never relies on the default
route:

- **mDNS**: browse and publish on physical LAN interfaces only (Avahi does this by itself; tun/wg interfaces are
  not multicast). If you send multicast yourself, set `IP_MULTICAST_IF` per interface.
- **Connections**: every service found comes with the interface it was found on. All sockets to that peer, TCP and
  UDP, are bound to that interface (`SO_BINDTODEVICE`, or bind to that interface's IPv4 address before
  `connect`). Never let the kernel pick the source address by the default route.
- **What a receiver announces** (spec/addresses.json `announce`): only addresses it listens on (an IPv4-only
  listener announces no AAAA record), and only on its LAN interfaces: up, not loopback, not by name in 1b's list
  (Docker's `docker0` and `br-…`, `veth…`, libvirt's `virbr…`, Podman's, Kubernetes' bridges, VPN tunnels; Apple's
  peer-to-peer Wi-Fi with its IPv6 link-local address alone, last). A VPN that is the only network is announced
  on. The interface with the default route first. Where the platform's responder publishes the host's addresses
  itself (Avahi, mDNSResponder, Windows' DNS-SD), the service is registered on each such interface by its index
  rather than on all of them, and the host's records there are the interface's own (a receiver listening on one
  family alone may still have the other's published by such a responder: the senders' race covers it). Android's
  NsdManager names no interface: there the receiver listens on both families on every address, so that nothing it
  announces refuses. A receiver may let the person choose the interface; one chosen that is gone or has no address
  is as if none was chosen.
- **Every address worth trying, in order** (spec/addresses.json `order`): a sender keeps all of a receiver's
  addresses that mDNS resolved, not one: IPv4 on one of its own LAN subnets first; then other IPv4 outside
  169.254/16; then global or unique-local IPv6; then IPv6 link-local, with the scope of the interface it was heard
  on; IPv4 link-local last. It leaves out what was heard on an interface that is not a LAN, and an address whose
  most specific subnet among its own is that of its own container or VM bridge (`docker0`'s 172.17.0.0/16 is on
  every Docker host: such an address would go into this computer's own bridge).
- **A race over them** (spec/addresses.json `fallback`, RFC 8305): the first at once, each next when the one
  before failed or 250 ms after it started, whichever is first; the first TCP connection made is kept, the
  others closed. One address that refuses (a receiver's IPv6 address where it listens on IPv4 alone, the link-local
  address of its Docker bridge it announced) never drops the receiver: each failure is logged with its reason, and
  the receiver is given up only when every address failed. TLS and the hello go over the connection kept; the
  media goes to its address (section 4).
- **Which of the peer's addresses comes first** (mDNS resolves a host to all of them, spec/addresses.json in
  luch-parity `pick`, the first of `order` without the sender's own subnets): an IPv4 address on a LAN interface first, outside 169.254/16; else a global or unique-local IPv6 address
  (not `fe80::/10`); else an IPv6 link-local one, always with the scope id of the interface it was found on
  (`fe80::1%en0`: without it the address means no interface); an IPv4 link-local address (169.254/16) last. A
  service found on several interfaces is reached on the LAN one when it has a usable address there. The media goes
  to the same address as the control connection (section 4), the receiver takes it only from there.
- **IPv6 sockets** are bound to the interface like IPv4 ones (`IPV6_BOUND_IF` on Apple systems, `SO_BINDTODEVICE`
  on Linux, `IPV6_UNICAST_IF` on Windows, `Network.bindSocket` on Android, or the scope id of a link-local
  address). A sender's media socket is bound to the control connection's own address before `connect`: the kernel
  would pick a temporary address that rotates, and the receiver takes media only from the control connection's. A receiver listens on IPv4 and IPv6 (two sockets, or
  one dual-stack socket with `IPV6_V6ONLY` off) on the same port numbers, and announces both families in mDNS. A dual-stack socket says an IPv4 peer as
  `::ffff:a.b.c.d`: that is the IPv4 address, compared as such (Windows: turn `IPV6_V6ONLY` off yourself). Limits
  and bans that count a peer's address (3a, 4n) count a global IPv6 one by its /64, which one device has whole.
  A link the sender serves (4a, 4b) names an IPv6 address in brackets (`http://[fe80::1]:47810/…`), without a zone:
  the receiver fetches a link-local one through the interface its control connection came on, and from the local
  address of that connection where it can; the sender takes a fetch from that address, or for a global IPv6 one
  from its /64 (the receiver may fetch from a temporary address). A receiver whose player cannot be given a zone
  (a platform player, a WebView) relays the link through a socket of its own on loopback, or answers the request
  with its usual `error` (`photo_failed`, `media_failed`, `doc_failed`) and a `detail` that says so.
- **Apple peer-to-peer Wi-Fi (AWDL, `awdl0`, and its `llw0`)**: two Apple devices with Wi-Fi on reach each other
  over it without a router, with IPv6 link-local addresses only. It is never swept (1b: `awdl` and `llw` stay in
  `not_a_lan`), never carries a stream to a device that is on the same LAN with an address there, and is used only
  for a service that mDNS found on it (`kDNSServiceFlagsIncludeP2P`, Network.framework's `includePeerToPeer`),
  only with that service's link-local IPv6 address scoped to `awdl0`. A BSD socket listening on every interface
  gets nothing from `awdl0` unless it sets `SO_RECV_ANYIF` (or is bound to it); Network.framework's listeners with
  `includePeerToPeer` do. Other systems have no AWDL and need nothing.

## 3. Control channel

TCP from sender to the receiver's port: TLS 1.2 or 1.3 to the `tls` port (v1), or plain TCP to the announced port
(v0, older senders). UTF-8, one JSON object per line (`\n`), at most 64 KiB per line.
Every message has `t` (type). Unknown fields are ignored; an unknown `t` is answered with `{"t":"error","code":"unknown","for":"<t>"}`.

```
sender   → {"t":"hello","v":0,"id":"<uuid>","name":"<host>","app":"luchd/0.1","want":["mirror","media","photo"]}
receiver → {"t":"welcome","v":0,"id":"<uuid>","name":"<display>","model":"<model>",
            "decoders":["video/avc","video/hevc","video/av01"],"max":"3840x2160","modes":[]}
either   → {"t":"ping","n":<int>}          answer {"t":"pong","n":<same>}
either   → {"t":"bye"}                     then close
```

- The receiver answers `hello` within 2 s or closes. `modes` lists what it can do now; v0 sends `[]`.
- `decoders`: the video MIME types the receiver decodes in hardware, of `video/avc` (H.264), `video/hevc`,
  `video/av01` (AV1) and `video/x-vnd.on2.vp9` (VP9, not sent by any sender yet). A receiver without the list (an
  old one) takes H.264.
- Either side pings every 10 s while idle; 30 s without any line = dead, close.
- One sender at a time may hold a *session* later; v0 allows any number of connected senders.
- On the TLS port the receiver answers `hello` with `welcome` (`"v":1`) when the sender is paired, else with the
  pairing of section 3a, and the `welcome` after it. On the plain port the `welcome` (`"v":0`, with `"tls_port"`)
  comes at once, but until the person allows that connection on the TV everything but `hello`, `ping`, `pong`,
  `bye` and `error` is answered `{"t":"error","code":"not_allowed","for":"<t>","detail":"..."}` (section 3a).
- `"probe":true` in a hello: discovery asking who is there (section 1b); the receiver answers and keeps nothing.

## 3a. Pairing (v1)

Both sides have a self-signed certificate, made once and kept: the receiver's key stays in the Android keystore, the
sender's in its own config directory, readable only by its user. There is no CA. Each side trusts the other for
being the certificate it *paired* with: it keeps the other's SHA-256 fingerprint (of the certificate's DER), and
that is all it checks. The receiver asks every TLS client for its certificate; the sender checks the receiver's
against its pin, and with no pin yet takes it only to pair.

```
sender   → {"t":"hello","v":1,...,"pair":true}         "pair": the sender has no pin for this receiver: pair even if known
receiver → {"t":"welcome","v":1,...}                    a paired sender: in, nothing on screen
         or {"t":"pair","step":"allow"}                 asking "allow?" on the TV first (something is playing)
         or {"t":"pair","step":"code","digits":6}       the code is on the TV (at once when idle, or after "allow")
         or {"t":"pair_refused","reason":R,"retry_s":N,"detail":"..."} then the connection is closed
sender   → {"t":"pair_commit","round":i,"c":"<hex>"}    one round per digit, i = 0..5
receiver → {"t":"pair_commit","round":i,"c":"<hex>"}
sender   → {"t":"pair_open","round":i,"n":"<hex nonce>"}
receiver → {"t":"pair_open","round":i,"n":"<hex nonce>"}   or pair_refused "wrong_code"
receiver → {"t":"paired"}, then {"t":"welcome",...}
```

`R` is `denied` (Deny on the TV), `dismissed` (Back), `timeout` (nobody answered in 60 s, or no code typed in
2 min), `wrong_code` (with `retry_s` only when this refusal banned the sender), `banned` (`retry_s` until it is asked
about again) or `busy` (another prompt is up or too many came lately; `retry_s`). `retry_s` and `detail` are optional.
A ban comes with a `detail` for the person, saying that someone at the TV can lift it sooner (see Limits below);
a sender shows it as it is, or says the same in its own words.

**The code check.** The TV shows six digits; the person types them on the sender. A commitment is
`SHA-256("luch-pair-1" | role | round | digit | nonce | sender fp | receiver fp)`: `role` is the byte `S` or `R`,
`round` one byte, `digit` its ASCII byte, `nonce` 16 random bytes, the fingerprints 32 bytes each, as this side saw
them in the handshake. In every round both commit before either opens, and the sender opens first; a side that finds
the other's opening wrong stops (the receiver answers `wrong_code`). Both sides then pin. Someone in the middle shows
each side a certificate of its own, so the fingerprints differ on its two sides: it must commit to each digit before
it is opened to it, and gets past the six rounds once in 10^5 tries even if it learns one digit; it never gets a
whole-code hash to try all million codes on offline (section 8).

**On the TV.** A small card in the corner, over whatever plays, which nothing pauses: "Linux Laptop wants to
connect" with the code and Deny, or Allow and Deny while a picture, a video, photos or a document is shown (a
stranger cannot flash a code over a film; Allow then shows the code in the same card). Back closes it, which is not
a refusal. Without the "display over other apps" permission it is a notification with the same buttons.

**Limits.** A sender chooses its own `id` and key, so the receiver trusts neither alone. Refusals (Deny, a wrong
code) count against the key and against the address: after 3 within an hour, both are not asked about for an hour
(`banned`). The ban is kept in memory only. The TV's status screen (its settings on a phone) lists each banned sender,
its name and address, with Unblock: that forgets the refusals of that address and key, and the next request is asked
about as usual. One prompt at a time, and at most 5 in 10 minutes from all senders together (`busy`). At most 20
senders are paired; the least recently used one goes. A sender pairing again under its `id` with a new key replaces
its old key. A paired sender whose hello says `"pair":true` (it has lost its pin) is asked about and shown a code like
a new one, under the same limits; its pairing stays until the right code renews it.

**Home and guest.** At home (the default) pairings stay. In guest mode they last one TV session: they are
forgotten when the TV goes to standby, and 24 hours after pairing in any case, so the next visit asks for the code
again. The status screen switches the mode and forgets all pairings.

**Older senders** (the plain port) cannot pair. Each of their connections is asked about with Allow and Deny (the
card says the sender has no encryption); Allow lets that connection in, nothing is remembered; refusals count
against the address as above; while banned, a connection is answered `not_allowed` with the same `detail` as
`banned` (how long, and that the TV can unblock it) and closed. They get no crash reports and their media is not sealed. A sender that has paired
with a receiver never falls back to the plain port for it: no TLS where there was TLS is refused as another device
under that receiver's name.

## 4. Mirroring (v1)

Modelled on Sunshine and Moonlight: UDP, no jitter buffer, loss answered with a fresh IDR.

```
sender   → {"t":"start","mode":"mirror","video":{"codec":"video/hevc","width":1920,"height":1080,"fps":60,
            "color":{"primaries":"bt709","transfer":"bt709","matrix":"bt709","range":"limited","bits":8}},
            "audio":{"codec":"audio/opus","rate":48000,"channels":2,"frame_ms":5,"sync":false},
            "watch_device":true}                             optional: the heat badge on the TV (section 5)
receiver → {"t":"ready","video_port":P,"audio_port":Q,       or {"t":"error","code":"start_failed","detail":"..."}
            "crypt":"aes-128-gcm","key":"<base64, 16 bytes>"}  over TLS only: the media key of this session
receiver → {"t":"keyframe"}                                 an IDR is needed (start, or after a loss)
either   → {"t":"stop"} / receiver → {"t":"stop","by":"receiver","reason":"back"|"screen_closed"|"screen_not_shown"}
receiver → {"t":"stats","decode_ms":..,"host_ms":..,"fps":..,"lost":..,"dropped":..,"shown_seq":N,"decoder":"..",
            "audio_latency_ms":N,"audio_after_video_ms":N,"video_hold_ms":N,"audio":{...}}
           "audio_latency_ms": the sound's arrival to the ear, p50 (= audio.audio_ms_p50), the same on every
           receiver; "audio_after_video_ms": how far the sound trails the picture; "audio": how it fares, below
           may also carry "battery" (percent), "charging", "thermal"
           ("none|light|moderate|severe|critical|emergency|shutdown"), "power_save", "interactive"
sender   → {"t":"sender_stats","rtt_ms":..,"host_ms":..,"fps":..,"mbps":..,"encoder":"..","res":"WxH",
            "capture":"screen"|"app_hidden"|"screen_off"}            capture optional: see "When sound comes and no picture"
receiver → {"t":"display","current":"WxH@Hz","output":"WxH@Hz","rotation":deg}
           how the picture's screen stands now: once it is up, and again whenever a phone turned it the other way
```

**Colour.** `video.color` says how the picture's pixels are to be read: `primaries` (`bt709`, `bt2020`), `transfer`
(`bt709`, `pq`, `hlg`), `matrix` (`bt709`, `bt2020nc`), `range` (`limited`, `full`), `bits` (8, 10), and for HDR an
optional `hdr_meta`: `max_cll`, `max_fall` (cd/m²) and `mastering` (`r`, `g`, `b`, `white` as [x, y]; `max_nits`,
`min_nits`). A sender sends one of three: SDR `bt709/bt709/bt709/limited/8`, HDR10 `bt2020/pq/bt2020nc/limited/10`,
HLG `bt2020/hlg/bt2020nc/limited/10`, and writes the same into the stream (VUI of H.264 and HEVC, AV1's sequence
header). Every sender picks it by one rule (luch-parity's `spec/hdr.json`): HDR only when its screen is captured in HDR
(in a transfer it can make, its own order first), the codec is HEVC or AV1, `hw.video[codec]["10bit"]` is true, its
encoder makes that codec in 10 bits and `hw.display.hdr` (section 5) shows the transfer (`pq` with `hdr10` or
`hdr10plus`, `hlg` with `hlg`). Otherwise SDR; a sender whose screen is in HDR then sends the system's SDR rendering of
it (tone-mapped), never an HDR picture marked SDR. The Android receiver tells its decoder (`KEY_COLOR_STANDARD`,
`KEY_COLOR_TRANSFER`, `KEY_COLOR_RANGE`, `KEY_HDR_STATIC_INFO`, Android 7+) and tries decoders with a 10-bit profile
first for a 10-bit picture; the screen goes into HDR by itself for an HDR picture. That is why the stream's own VUI must
say the transfer too: on a MediaTek TV (checked on an XGIMI Horizon 20 Pro) the video path switches the screen to HDR10
from the bitstream's VUI alone (PQ in the VUI is enough, without the HDR SEI), while the decoder's keys only mark the
layer (BT2020_ITU_PQ) and leave the screen SDR. Without `color` (an older sender) a receiver reads the stream's VUI alone. The phone sends SDR (MediaProjection's picture is SDR).

**Turning.** On a phone or tablet the picture's screen turns with the device (as the person's auto-rotate allows); a
TV's never does. `display` gives the screen's size the way it stands (`current`, and `output` where the welcome has
it: section 5) once the picture is up and again each time it turns between on its side and upright. A sender that draws a screen of the
receiver's own (a virtual screen at the receiver's mode) makes it again the same way up, with a new `start` on the same
connection, once the turning has settled; a sender that shows its own screen as it is need do nothing, the receiver
fits the picture. Until the first `display` a sender takes the receiver to be on its side: the welcome's `current` is
how the receiver's own screens stood, which may be upright on a phone held on its side.
`output` in `display` is for the record only: a sender sizes the picture from the welcome's (section 5) and does not
size it again when a `display` arrives.

**A later start in the same session.** A second (or third, ...) `start` on the same connection, without a `stop`
between, means the sender changed the picture's codec or size and the session goes on. It happens when:

- an encoder refused at the start of the show, after a first `start` had been sent (the sender walks its ladder:
  the hardware encoders of every codec the receiver shows, the most compact first, then H.264 in software);
- an encoder that was working broke in the middle of the show (a GPU reset, a VA-API or Media Foundation error, a
  device removed, a MediaCodec `CodecException`, or no frame for a few seconds) and the next rung is another codec or
  another size. The rung that broke is not taken again in that session;
- the size changed (a phone turned, a virtual screen made again).

The receiver answers it as any `start`: a new `ready` (new ports, and over TLS a new `key`), its decoder made again for
the new codec and size, a `keyframe` asked for. It keeps the screen up and the session on: no `stop`, no going back to
its home screen. Only the codec, the size and the media's ports and key change. The next rung in the *same* codec and
size (another encoder of the same codec, e.g. a hardware H.264 that broke, then H.264 in software) sends no `start`: its
first frame is an IDR with its parameter sets, which the receiver's decoder takes as it is.

Both sides say so in their logs, in the same words on every platform (after each one's prefix: `[luchd]` on Linux,
`[luch-win]` on Windows, the `Luch` tag in Android's logcat for both its sender and receiver, `[luch-recv] <sender>:`
for the desktop receiver, the Mac app's lines in `~/Library/Logs/Luch/luch.log` (its receiver's start with `viewer:`),
and `Luch:` in the browser's console for a web receiver).
The sender:

```
encoder <codec> <encoder> refused at start: <why>; next <codec> <encoder>     (or "; no other encoder": the show ends)
encoder <codec> <encoder> broke mid-show: <why>; next <codec> <encoder>      (or "; no other encoder": the show ends)
start again with <codec> <W>x<H>: <encoder> refused at start                  each later start it sends, and why:
start again with <codec> <W>x<H>: <encoder> broke mid-show                    an encoder refused or broke,
start again with <codec> <W>x<H>: new size                                    or the size changed
<codec> goes on with <encoder>: no new start, a keyframe first               the next rung is the same codec and size
```

The receiver, on each `start` after the first of a session:

```
start again in this session: <old codec> <oW>x<oH> -> <codec> <W>x<H>; decoder reopened
```

So `encoder video/av01 av1_vaapi broke mid-show: encode: vaSyncSurface failed; next video/avc h264_vaapi`, then
`start again with video/avc 1920x1080: av1_vaapi broke mid-show` on the sender, and `start again in this session:
video/av01 1920x1080 -> video/avc 1920x1080; decoder reopened` on the TV, are one step down, not a new show: the
picture stops for a moment and goes on in H.264.

The receiver ends a session itself with `reason` `back` (Back on the remote) or `screen_closed` (Home, another app
on top, or the screen staying off; on Android 8+ the session first goes on without the screen, muted, and ends with
`away_timeout` after 15 minutes if the screen does not come back). A TV whose screen is asleep is woken by `start` (and by every other show: `media`, `photo`, `doc`, `open_app`, and
by a takeover or direct question; not by a stranger's pairing card, not by a turn within a show, nor by a later `start` on the same connection). A box on a TV's
HDMI input woken from sleep then turns the TV on and switches it to its input by itself (HDMI-CEC One Touch Play, when
CEC is on in the box and the TV; AOSP from Android 12, the vendor's before); a box already awake does not, and a
receiver cannot send CEC. The picture may be stopped for a
moment while the TV wakes up, so a stopped screen gets a second to come back before the session counts as closed,
and the receiver asks for a `keyframe` for the new surface. If the system will not open the screen at all (for 5 s
after Home on older Android, or without the "display over other apps" permission), the receiver asks again each
second and after 8 s ends the session with `screen_not_shown` (a minute when the notification to tap is up). Sound
only (4d) asks for its "now playing" screen the same way, but its sound plays without it, so it is not ended: the
asking stops. See "When the screen does not come up" below.

**Audio modes.** No `audio`: picture only, the lowest latency. `audio` without `sync`: the sound plays as soon as
its jitter allows (the playout, below), `audio_after_video_ms` (stats) after the picture. `"sync":true`: the receiver holds each picture back by
that much (`video_hold_ms` in stats), so both come out together, at the cost of that much picture latency. On
Android 7+ the receiver cuts the audio buffer to about 20 ms and `sync` is not worth it; on Android 5 and 6 it
cannot (`limits` in the welcome, section 5), and the sender should let its user choose between the three.

The sender sends from a socket bound to the LAN interface (section 2); the receiver takes media only from the
address of the control connection (the same address family: IPv4 control, IPv4 media; IPv6 control, IPv6 media,
the link-local address with the same scope). `codec` should be
`bench.prefer` (section 5) when the sender can encode it.

**Sealed media (v1).** With a `key` in `ready`, every frame is sealed with AES-128-GCM as a whole before it is cut
into shards: the shards carry ciphertext, the last one ends with the 16-byte tag, and `frame length` counts the tag.
The nonce is `kind | 0 0 0 | frame sequence (u32) | 0 0 0 0`; the associated data is the 24-byte header with the
shard index zeroed and the parity bit cleared (the same for every shard of a frame). Audio is sealed the same way,
one packet a frame. The receiver opens a frame when its last shard is in, before anything in it counts: one that does
not open is a lost frame (an IDR is asked for), so a forged packet costs a glitch at most. A new key every session;
the sequence never repeats under one key.

**Packet**: a 24-byte big-endian header, then a data shard of up to 1376 bytes.

| Offset | Size | Field |
|---|---|---|
| 0 | u8 | kind: 1 video, 2 audio, 3 clock (section 4k) |
| 1 | u8 | flags: bit0 IDR, bit1 codec config, bit2 parity shard, bit3 new timeline, bit4 clock reply (4k), bit5 redundant sound copies follow (audio) |
| 2 | u16 | shard index |
| 4 | u16 | data shards in the frame |
| 6 | u16 | parity shards (0 for now; Reed-Solomon FEC later) |
| 8 | u32 | frame sequence, per kind, +1 per frame |
| 12 | u32 | pts in µs (capture time, low 32 bits; one clock for video and audio) |
| 16 | u32 | frame length; the frame is the data shards joined and cut to this |
| 20 | u16 | host latency, capture to send, in 0.1 ms |
| 22 | u16 | playout delay D in 0.1 ms (section 4k); 0 = as soon as possible, what older senders send |

**Video**: `codec` in `start` is `video/avc` (H.264), `video/hevc` or `video/av01` (AV1), one the receiver lists in
`decoders`. One access unit per frame, no B-frames, one reference frame, an IDR only when asked for (flags bit0 set
on it and only on it).

- H.264 and HEVC: Annex-B (start codes), parameter sets (VPS/SPS/PPS) inside every IDR access unit.
- AV1: one *temporal unit* per frame, in the low-overhead bitstream format of the AV1 spec (section 5, what IVF and
  WebRTC carry; not the length-prefixed Annex B of the spec, and not the AV1CodecConfigurationRecord `av1C` of
  MP4): OBUs one after another, each with `obu_has_size_field` = 1. Main profile (`seq_profile` 0), 8-bit 4:2:0.
  A temporal delimiter OBU may open the unit (encoders put one there; the receiver drops it). The "IDR" is a key
  frame (`frame_type` KEY_FRAME, shown: it resets every reference; an intra-only frame is not one), and its unit
  carries the sequence header OBU, after the temporal delimiter and before the frame: `TD, SEQUENCE_HEADER, FRAME`
  (a frame header and tile groups instead of the FRAME OBU are fine too). Every unit holds exactly one shown frame,
  as it is to be drawn: no hidden frames for later (alt-ref), no `show_existing_frame`, no frames put off (lag in
  frames 0), so no extra delay; tiles, metadata OBUs and padding are fine. An encoder that hands the sequence header out separately (a
  codec-config buffer, often an `av1C` record: `0x81`, three bytes, then the OBUs) still sends it in every key
  frame's unit. The receiver keeps the last sequence header it saw and gives it to a decoder it makes again (a new
  surface) in front of a key frame that came without one, but senders must not count on that.
**Audio**: `codec` in `start`'s `audio` block is `audio/opus` (also when `codec` is left out) or `audio/pcm`, one the
receiver lists in `hw.audio` (section 5). Every sound packet
carries one whole frame in one datagram, under the same 24-byte header (kind 2, shard index 0, one data shard), the
same `pts` (the frame's first sample, on the video's clock), the same playout delay D and the same sealing as any frame.

- Frame length: `frame_ms` in `start`'s `audio` block says how long the sender's frames are (5 when left out). Opus
  frames may be 2.5, 5, 10, 20, 40 or 60 ms long (Luch's senders: luchd 5, the Mac 20 by default); PCM ones at most 5.
  A receiver plays each packet at its own length (an Opus packet says it in its TOC byte, a PCM one in its size), and
  stands in for a lost one for the length of the last: it never takes a packet for 5 ms because most are.
- `audio/opus`: one Opus packet per datagram. A codec-config packet (flags bit1) carries the 19-byte OpusHead; it
  comes first and again with every video IDR. The receiver takes its pre-skip as the decoder's delay once, for the
  stream: a repeated OpusHead is not applied again (that would cut the pre-skip out of the sound each time). Sealed,
  an OpusHead needs a sequence number of its own (the nonce); it takes it from the top half (bit 31 set, counting up),
  so that the frames' own numbers run on without a gap: a gap is a lost frame to the receiver.
- `audio/pcm`: raw PCM, signed 16-bit little-endian, interleaved (left, right), 48000 Hz, 2 channels (`rate` 48000,
  `channels` 2), frames of at most 5 ms: 240 samples per channel, 960 bytes, `frame_ms` 5. No codec-config packet and
  no OpusHead: the first packet is sound. The frame is played as it is; a length that is no whole number of samples
  is cut to whole ones.

Why both. PCM has no codec delay (Opus adds its 2.5 ms look-ahead and the decoder's own buffering), needs no decoder
(an Apple receiver has no Opus in the system; a MediaCodec decoder is one more thing that fails), and is what ALVR
sends from a PC to a headset. It costs about 1.5 Mbit/s (48000 × 2 × 16 bits, plus a header every 5 ms) against
Opus's 128 kbit/s, which is nothing on a wired LAN or next to the picture, but is twelve times the airtime on a busy
Wi-Fi. A receiver lists the formats it plays best first, and a sender sends the first of them it can (section 5).

A receiver refuses a start whose sound it does not play with `{"t":"error","code":"codec","detail":"<the codec>",
"for":"start"}`; the sender may start again without `audio`, and the picture then goes on silent.

**Redundancy.** To a receiver whose welcome has `hw.audio_red` (section 5), a sender may put copies of earlier
frames into each sound packet, so that a frame lost on the way is still played from a later packet. Flags bit5 set;
after the frame's `frame length` bytes come a u8 count, then each copy: the earlier packet's 24-byte header as it was
sent, then its payload as it was sent (sealed, with its tag: the same bytes under the same nonce, nothing new), that
header's `frame length` long. Which frames: Luch's senders copy n−2 and n−4 with 5 ms frames (two lost in a row are
repaired too), n−1 and n−2 with 10 ms frames, n−1 with longer ones, so each repair comes 10 to 20 ms after the frame.
The datagram stays within the header and one shard (1400 bytes): a copy that does not fit is left out, so raw PCM's
960-byte frames never carry one. A receiver opens each copy with its own header as associated data, plays a copy of a
frame it has not had, and ignores the rest; while losses come, its playout delay also covers the copies' wait. An older
receiver reads `frame length` bytes and never looks past them.

**Playout.** Every sound frame is played at its `pts + D`. With a group (4k) D is the group's, on the group's clock:
a new D is taken at once, rising by whole pitch periods of the sound just played where it has them (no fade, no step
in the wave; the regulator takes the remainder), else behind a fade. The playout keeps the track filled to its buffer
and nothing beyond, so nothing is ever dropped for want of room; the sender's and the DAC's clocks are followed by
dropping or repeating single frames (at most 0.1 %, each folded into its neighbours), and anything more than 20 ms off
is set right at once behind a 3 ms fade.

Otherwise (D = 0 in the header, what senders without a group send) the receiver chooses D itself, as luch-recv and
the web receiver do: it reads the sender's clock from the arrivals (the floor of arrival − pts over the last half
minute, whose slope is the two clocks' drift; a floor that no packet comes within 2 ms of for half a second goes up to
the least of them, and comes down at once to any packet below it), and takes for D the larger of the 95th percentile
of how late packets came above that floor over the last 2 s (packets that come within 0.5 ms of each other, sent
together or held together, count once, as late as the latest) and the 95th percentile of the latest arrival of each
half second over the last 30 s (the fourth latest of 60), at most 30 ms, plus its output's own path (at its recent
peak), the wait for copies and its decoder's lag (at most 50 ms together) and a 3 ms margin. D rises at once and
falls by at most 1 % of the time passed. Nothing is held: neither a late packet's lateness nor a stall's length (a
Wi-Fi link that stalls for 40 to 80 ms every second or so has a stall in most half seconds, so D covers them up to
the cap; a long stall now and then is stretched over, then caught up). The playout keeps to D by dropping or
repeating single frames (at most 0.1 %, each spread over 20 ms); later than D by a whole pitch period and 1 ms, it
leaves one period out, cross-faded, at most every 100 ms (every 30 ms beyond 50 ms late); beyond 120 ms late it skips
at once, cross-faded; more than 20 ms early it fades out and waits in silence. With nothing at all to play (a stall),
the sound is stretched a whole pitch period at a time and the frame still to come is waited for and played, not
dropped; the stretch is full for 30 ms, fades by 90 ms, and the sound then starts again at D. No gain moves faster
than 1/240 a frame: every start, stop, skip and fade takes 5 ms or more. The receiver measures the first half second
before it plays.

**Loss.** A sound frame that never comes (a gap in the sequence, no copy in time) is stood in for when its time comes,
never left as a click. With a group: the end of the frame before it played backwards under a short fade (3 ms, raised
cosine) to silence, for the lost frame's length, and the frame after it faded in. Without one: the sound before it
continued a pitch period at a time (the stretch 10 to 15 ms back that best matches the last 5 ms, the sound waiting
blended into it over 2 ms), at full level for 30 ms, silent by 90 ms, and blended into the frame after it. A frame
that comes late or out of order is played in its place if its time has not come (Opus is decoded in sequence: the
decoder waits for a missing packet until its time, then goes on without it). The same for both formats (Opus after
its decoder).

**Sound stats.** `stats` carries `"audio"` in every session with sound, the same names on every receiver, counted
from the session's start:

| Field | |
|---|---|
| `underruns` | the output ran dry (Android: `AudioTrack.getUnderrunCount`) |
| `overflow_dropped` | frames thrown away unplayed: too late to start with, skipped to catch up (0 with a group, whose playout never overfills) |
| `plc` | frames stood in for (lost, or not in time) |
| `late` | frames that came after their time had gone by |
| `dropped`, `repeated` | single frames dropped or repeated to follow the clocks |
| `resyncs` | jumps of more than 20 ms set right behind a fade (and each change of D taken at once) |
| `rate_ppm` | the drop (+) or repeat (−) rate in use now |
| `target_ms` | D now |
| `audio_ms_p50`, `audio_ms_p99` | arrival to the ear, ms, over the last frames |

A receiver may add its own fields; Android adds `stretches` (with a group: rises of D taken as whole pitch periods of
the sound just played, not counted in `resyncs`; without one: pitch periods stretched while nothing was there to play,
also counted in `plc`), without a group `accelerated` (periods left out to catch up) and `faded_out` (stretches that
ran out, the sound faded to silence), `repaired` (frames played from a redundant copy), `decoder_full`
(packets the Opus decoder had no room for), `decode_ms` (the Opus decoder's lag, p99, which D also covers), `output_ms` (the output's own path that D covers: `audio_ms_p50` less it is the receiver's own share), `track_rate` (the rate the track runs at: the output's own, 44100 on some
TVs, the sound resampled to it), `fast` (the track got the system's low-latency path, Android 8+), and without a group
`jitter_ms` (the lateness D covers), `sender_ppm` (the sender's clock against this one) and `target_rises`.
`out.audio_concealed` (section 4k) is `plc` again, for older senders.

**Receiver rules**: a frame goes to the decoder the moment its last shard arrives. A frame is lost when a packet of a
later frame arrives; after a loss everything is dropped until an IDR, which is asked for once a frame completes
again, and again after about RTT + 100 ms if none comes. Of the frames decoded at once only the newest is drawn.

**Who may take the screen.** A `start`, `photo`, `media` or `doc` while something is shown goes on at once when it
comes from the computer whose show it is: the same `id` in its hello, on any of its connections (a Mac casts on
one and mirrors on another). That computer wants something else shown, so the old show ends: a session or show on
another of its connections gets `{"t":"stop","by":"receiver","reason":"replaced"}`. The same connection's same kind
(another quality of a video, the screen switched within a session) replaces itself as before. From another computer
the TV asks its person (the card of section 3a, with its own question); Allow ends what is shown, with that stop to
its sender, and lets the new one in; Deny, Back or no answer is `{"t":"error","code":"busy","for":"<t>"}`. The TV asks
one thing at a time: while a pairing (3a) or another question is up the request is `busy` at once, with nothing shown,
and a question goes away when its sender disconnects. A show that waits because its screen did not come up (below)
is on nobody's screen: nobody is asked, the new show takes its place and its sender gets the `replaced` stop.

**When sound comes and no picture.** A receiver that got sound (or `sender_stats`) and not one video datagram, of any
kind, in the first 5 s of a session (each `start` counts as one) says so on its screen in plain words, in its log and
in a problem report, and says it again only when the reason changes; the words go when the first video datagram comes,
and its log then says how late. The reason comes from the sender's latest `sender_stats`, the last `fps` it gave (luch-parity's
`spec/no_picture.json` is the rule): `capture` `app_hidden` (the person shared one app and it is not on the sender's
screen: open it there), `screen_off` (the sender's screen is off), else `fps` 0 (the sender makes no picture: stop and
start again there), `fps` above 0 (it sends and none arrives: the network drops it), no `fps` at all (an older
sender: no picture yet). `capture` (optional, protocol/schema/sender_stats.json) is what the sender's capture shows
now: `screen` (the default), `app_hidden` (Android 14+: MediaProjection's `onCapturedContentVisibilityChanged`) or
`screen_off`; a value a receiver does not know reads as absent. A sender whose shared app goes off its screen tells
its person at once that the TV now gets the sound alone. A sender's encoder that makes no first frame in 3 s with its
screen on and drawn (the shared app shown) is nudged (the display given its surface again, which draws a frame) as a
still one is, and broken when 3 nudges 2 s apart bring nothing: the ladder's next rung takes over ("A later start in
the same session"). Android's log lines:

```
no picture 5 s after the start: <reason>; sound packets N, video datagrams 0, sender says fps F[, capture C]
                                                                    (or ", no sender_stats")
video from <addr>:<port>, <ms> ms after the start[: the picture came late, after the TV said it had none]
mirror ended: in=.. rendered=.. dropped=.. lost=.. decoder=.. datagrams=<video datagrams> sound=<sound packets>
```

**When the screen does not come up.** A receiver in the background may not be allowed to bring its screen up (Android
10+ without the "display over other apps" permission; up to 5 s after Home on older Android). A receiver answers
`photo_ready`, `media_ready` and `app_opened` only once its screen is up (`doc_ready` once the file is in and the
screen up; `app_opened` once the app's start went through, else `no_app`), and starts the screen again each second.
Still not up after about 6.5 s (past the 5 s older Android holds a start after Home):

```
receiver → {"t":"error","code":"screen_not_shown","for":"photo"|"media"|"doc"|"open_app"}
```

The show is not over: the TV says on its screen who shows what and to open Luch, and the show waits there for a
minute. Opened then, the screen comes up and the ready follows late, as if it had just come. Nobody opens it:
`{"t":"stop","by":"receiver","reason":"screen_not_shown"}` (none for `open_app`, which has nothing to stop). A sender
says it to its person at the error, in words: the TV did not open the player, open Luch on the TV, or let Luch open
it by itself: Luch's settings on the TV, "Open shows by itself", which shows the way for that TV (Android's page, or
`adb shell appops set <package> SYSTEM_ALERT_WINDOW allow` with the package of that build: `ru.toxblh.luch`,
`ru.toxblh.luch.dev` for a development one). It keeps the show going on its side (its files served, its commands
queued) until the stop, a late ready or the person cancels; it waits for the first answer at least 10 s, as the
error comes at about 6.5 s. Mirroring answered `ready` with its ports already: it
ends with that stop reason, as above (sound only goes on). An older receiver answers the ready at once and never says
this: a sender that hears nothing more (no `media_state` within about 10 s of `media_ready`) may tell its person the
same.

## 4a. Photos

A sender shows pictures full screen, one at a time, in a list the person can go through on the remote. The receiver lists
`"photo"` in `modes` (welcome) when it can; the sender says `"photo"` in `want`.

```
sender   → {"t":"photo","index":0,"items":[{"url":"http://<sender>:<port>/<token>/0","mime":"image/jpeg","name":"IMG_1.jpg"}, ...]}
receiver → {"t":"photo_ready"}            or {"t":"error","code":"photo_failed"|"busy"|"screen_not_shown","detail":"..."}
either   → {"t":"photo_index","index":n}  the receiver after every turn, the sender to turn to another photo
either   → {"t":"photo_view","index":n,"zoom":z,"cx":x,"cy":y}   how far into photo n the TV looks
either   → {"t":"stop"}                   receiver adds "by":"receiver","reason":"back" when the person leaves
```

- The files do not go over the control channel (a line is at most 64 KiB). Each `url` is a plain HTTP GET the sender serves
  for the time of the session, with a random token in the path and only to the receiver's address. At most 200 items.
- The receiver must refuse a list whose links point anywhere but the address the control connection came from, and fetch
  with a plain `HTTP/1.0 GET` (Android refuses cleartext through its own HTTP stack; the link is on the local network).
- `photo_index` is like a document's `doc_page` (4g): a phone's notification goes to the next photo with it, and
  shows which one is up from the receiver's. An older receiver answers it `unknown`; a sender then sends the whole
  `photo` again with the new `index` (and takes the `stop` with `reason` `replaced` that the receiver sends to the
  same connection for the old list as part of it).
- `photo_view` zooms: `zoom` 1 is the whole photo fitted on the screen (at most 8), `cx`, `cy` the centre of what is
  seen as fractions (0 to 1) of the upright photo's width and height, so both ends mean the same part whatever their
  screens. The receiver says it after each change made with its remote (OK goes to 2×, 4×, then back to 1; the
  arrows move a third of the screen while zoomed, and turn photos only at 1; Back first goes back to 1); the sender
  sends it as the person pinches and drags, as often as the connection takes, the last one always. Neither says the
  other's back. Each keeps the view inside the photo and ignores one whose `index` is not the photo up; a turn
  starts the next photo at 1. The receiver draws the part seen from the original file at the screen's sharpness
  (Android: BitmapRegionDecoder), not from a picture decoded whole. An older receiver answers `unknown`, and the
  sender stops sending it.
- `image_types` (welcome, optional): the picture formats this receiver decodes, as MIME types, for example
  `["image/jpeg","image/png","image/webp","image/gif","image/bmp","image/heif","image/avif"]`. JPEG, PNG, WebP, GIF
  and BMP are always there; `image/heif` (HEIC included) and `image/avif` only when the receiver's own decoder read a
  sample of each (Android: HEIF from 9, AVIF from 12 on some devices, later on others). A sender sends a photo whose
  type is listed as the original file, and a JPEG made from it (upright, `"mime":"image/jpeg"`) when it is not; a
  receiver without the field gets originals, as before. `image/heic` counts as `image/heif`.
- A new `photo` replaces the list. The receiver shows each picture fitted on black, rotated by its EXIF orientation,
  down-scaled to what the screen can use; left and right on the remote (or a swipe) go to the neighbour, Back leaves.
- Something already on the screen (a mirroring session, photos, a video, a document): see "Who may take the screen"
  in section 4.

## 4b. Media

A sender hands the receiver a video (or a sound) to play itself, in the file's own quality, the way Cast and AirPlay
do: the picture does not depend on the sender's screen. The receiver lists `"media"` in `modes` when it can.

```
sender   → {"t":"media","via":"direct"|"sender",
            "src":[{"url":"...","mime":"video/mp4"|"application/vnd.apple.mpegurl"|...,"w":3840,"h":2160,"codec":"hevc",
                    "fps":30}],
            "headers":{"Referer":"...","User-Agent":"...","Cookie":"..."},
            "title":"...","poster":"<url>","start":12.5,"rate":1.0,"paused":false,
            "page":{"title":"<the tab's title>","icon":"<url of the tab's icon>"},
            "subs":[{"id":"s1","url":"...","mime":"text/vtt"|"application/x-subrip"|"application/pgs","lang":"en","label":"English",
                     "default":false,"forced":false}]}
receiver → {"t":"media_ready"}            or {"t":"error","code":"media_failed"|"busy"|"bad_link"|"screen_not_shown","for":"media","detail":"...",
                                              "why":"cannot_decode","format":{"codec":"video/x-vnd.on2.vp9","w":3840,"h":2160}}
receiver → {"t":"media_state","state":"loading"|"playing"|"paused"|"ended"|"error","pos":12.5,"dur":3600.0,
            "rate":1.0,"live":false,"w":3840,"h":2160,"by":"receiver"|"sender",
            "tracks":{"audio":[{"id":"a0","lang":"en","label":"..."}],"sub":[{"id":"s1","lang":"en","label":"English"}]},
            "sel":{"audio":"a0","sub":null},"detail":"<on error>",
            "why":"cannot_decode","format":{"codec":"video/x-vnd.on2.vp9","w":3840,"h":2160,"fps":30}}   on that error
sender   → {"t":"media_cmd","do":"play"|"pause"|"toggle"|"seek"|"skip"|"rate"|"audio"|"sub"|"state"|"next"|"prev"|"stop",
            "pos":<s, seek>,"by":<s, skip, may be negative>,"rate":<rate>,"id":<track id, audio/sub; null = subtitles off>}
either   → {"t":"stop"}                   receiver adds "by":"receiver","reason":"back"|"ended"|"screen_not_shown"|"stopped_elsewhere" when it ends by itself
```

- **What is played.** `welcome` lists the MIME types `media` plays in `media_types`; a receiver that plays DASH lists
  `application/dash+xml` there (and Smooth Streaming `application/vnd.ms-sstr+xml`). A sender casts a DASH manifest
  only to a receiver that lists it; older receivers (MediaPlayer) do not. `src` lists the same content in one or
  more forms (the `<source>`s of a page, or the variants a
  site offers); the receiver plays the best one it can: a MIME type it can play, no bigger than its screen, a codec,
  size and rate (`fps`, optional) its decoders play by `hw.play` (section 5): those a hardware decoder plays first,
  then those only a software one does, then those that dropped frames here before (`lowered`); within each the
  biggest. A source that gives no codec or no size is the player's to find out. An HLS or DASH playlist is one
  `src`: the receiver picks its variant itself by the same criteria, up to its own screen, which is what makes a 4K
  video play in 4K from a sender with a 1080p screen, and a 1080p variant on a TV whose decoders stop there.
- **What the TV cannot decode.** When every source is beyond its decoders (by the sizes the sender gave), the
  receiver refuses with `media_failed` and `"why":"cannot_decode"`, the biggest such source in `format`, and a
  `detail` for people: `this TV cannot decode VP9 2160p`. When the player finds it out itself (a file that did not
  say, or a decoder that would not start for a format beyond what it declares), `media_state` goes to `error` with
  the same `why`, `format` and `detail`. This is the TV's limit, not a failure: a sender shows the `detail` as it is
  (and may offer a smaller source or mirroring), and does not file it as a crash. An older receiver sends neither
  `why` nor `format`.
- **What the TV cannot play, the sender converts.** Before it sends a file (or a link it relays), a sender reads what
  is in it (container, video codec, profile, bit depth, size, rate, sound tracks) and holds it against the welcome:
  the container's MIME type against `media_types`, the video against `hw.play.video` by the rules above, the sound
  track it plays against `hw.play.audio`. What does not fit it converts on the fly, the cheapest way first: the
  container only (the streams copied), then the sound only (to AAC stereo, or to AC-3 where the TV takes it, the
  picture copied), then the picture too, with the sender's hardware encoder (VA-API or NVENC, VideoToolbox, Media
  Foundation, MediaCodec; H.264 on the processor where none of them opens), in the best codec the TV plays in hardware and no
  bigger than its screen (`hw.display.output`, else `current`) and the decoder's size at the source's rate. An HDR
  picture (PQ or HLG) stays HDR in 10 bits where the TV's decoder and screen take them and the sender's encoder makes
  that codec in 10 bits; else it goes in 8 bits tone-mapped to SDR BT.709 (linear light from PQ or HLG, the brightest
  channel rolled off so that the picture's peak, its MaxCLL, else its mastering display's, else 1000 nits, is SDR
  white and HDR's reference white of 203 nits a little under it, BT.2020's colours into BT.709's by BT.2087's matrix,
  then a 2.4 gamma), never an HDR picture marked SDR. The converted stream goes `via:"sender"` as an HLS VOD
  playlist (`application/vnd.apple.mpegurl`) of fMP4 pieces that the sender makes as they are asked for, so the TV
  can seek anywhere; its `src` has the codec and size of what it carries. A `media_failed` or `media_state`
  `error` with `"why":"cannot_decode"` for a source the sender did not convert makes it send the same `media` again,
  once, converted (the picture re-encoded to fit `format`), from the position it had. Subtitle files of `subs` stay
  separate. A receiver whose `media_types` does not list HLS (or that sends none) gets the file as it is: there
  is nothing to convert it to.
- **Subtitles of a converted film.** A file sent as it is keeps its subtitle tracks for the TV's player. A converted
  one offers each text track (SubRip, ASS/SSA, MP4's timed text, WebVTT) as an HLS subtitle rendition in its master
  playlist, `master.m3u8`. A Luch receiver is then sent `subs.m3u8` (its `src`): the same renditions, its one variant
  the media playlist with the sound the sender chose, as without subtitles. Each is `#EXT-X-MEDIA:TYPE=SUBTITLES,
  GROUP-ID="s"` with `NAME` its title, else its language, else `Subtitles N` (N its place among the file's subtitle
  tracks, from 1; a name repeated gets its place among the renditions, as for sound), `LANGUAGE` as the file tags it,
  `DEFAULT=YES` for the track shown first, `AUTOSELECT=YES`, `FORCED=YES` for one the file marks forced, and `URI`
  `s<k>/index.m3u8` (k its place among the subtitle tracks, from 0); the variant names the group (`SUBTITLES="s"`).
  That playlist is a VOD playlist of one WebVTT piece of the whole film, `0.vtt` (`text/vtt`), whose `X-TIMESTAMP-MAP`
  maps its cue times (from the film's start) onto the fMP4 pieces' times, so they line up after any seek. The cues are
  the track's text as it is, in UTF-8: ASS's first eight fields and its `{\...}` override tags dropped (`\N` a new
  line), MP4's timed text without its 2-byte length, SubRip's `<i>`, `<b>` and `<u>` kept, its `<s>`, `<font>` and
  `{\...}` dropped, and any other `<` left as text. The sender reads every offered track in one pass over the file,
  begun with the conversion. The track shown first is the first the file marks forced, else the first it marks
  default, else none. A picture track (PGS, DVD's VobSub, DVB), which no HLS player reads, is burnt into the picture
  when it is that track and the file marks it forced, and only then (one marked default alone is left out, the
  picture untouched): the picture is then re-encoded even where it could have been copied, and the plan says so
  (`why`). Its bitmaps are scaled with the picture and blended into it in the encoder's colours (an HDR picture kept
  in 10 bits gets them at SDR's reference white, 203 nits). Other picture tracks are left out. A receiver whose
  welcome lists a picture track's format in `sub_types` gets every such track instead, nothing burnt in: each as a
  file of its own in `media`'s `subs`, `p<k>.mks` beside the playlist (k its place among the subtitle tracks, from
  0), a Matroska file of that track alone, its packets as they are (no decoding), their times from the film's start
  as the pieces' are and its default and forced marks as the film's; the entry gives the format as `mime` (the
  track's, `application/pgs`...), `id` `p<k>`, `lang` as the file tags it, `label` as a rendition's `NAME`, and
  `default` (the track shown first) and `forced` (the file marks it forced). The receiver shows the forced one from
  the start, as its player does a forced track of a file sent as it is; the rest are there to choose, off. The
  sender answers such a file only once it has read the whole film (up to a minute's wait per request, then 503), so
  the receiver starts the film without it, asks again on a 503 or a broken connection, and adds the track when it
  comes; a track with nothing in it, or that could not be written, is no file (404) and is left out. Only Cast,
  AirPlay and DLNA TVs, and receivers that list none, still get a forced one burnt in.
- **Cast, AirPlay and DLNA TVs.** A sender plans a local file for them the same way, as if their welcome said what
  follows; they send no `cannot_decode`. A DLNA TV that refuses a converted playlist (a SOAP error for
  `SetAVTransportURI` or `Play`) is sent the file as it is, once. Only what such a TV surely does not play is
  converted: a decoder said "to 4K" plays 3840x2160 at 60 in 10 bits, and its screen then shows HDR10 and HLG;
  sound `by` decoder unless said. Google Cast (the Default Media Receiver; a converted playlist goes by a master
  playlist, `master.m3u8` beside `index.m3u8`, whose one `EXT-X-STREAM-INF` gives `BANDWIDTH`, `RESOLUTION` and
  `CODECS` as RFC 6381 names read from the init piece (`avc1.64001F`, `hvc1.2.4.L153.B0`, `av01.0.08M.10`,
  `vp09.00.31.08`, `mp4a.40.2`, `ac-3`, `ec-3`, `Opus`, `fLaC`; no `CODECS` at all when a track cannot be named; a
  film of several sound tracks instead offers each as an audio rendition, `#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a"` with
  `NAME` its title, else its language, else `Sound N`, `LANGUAGE` as the file tags it, `DEFAULT=YES` for the one
  chosen, `CHANNELS` and `URI` `a<k>/index.m3u8`, the variant `v/index.m3u8` being the picture alone with `AUDIO="a"`
  and `CODECS` the picture's and each sound's; every part's pieces start where the whole's do, and `index.m3u8` stays
  the picture with the chosen sound for TVs that do not read a master playlist), with `hlsSegmentFormat` and
  `hlsVideoSegmentFormat` `fmp4`): `video/mp4`, `video/webm`, `video/ogg`, `audio/mpeg`,
  `audio/mp4`, `audio/aac`, `audio/flac`, `audio/ogg`, `audio/wav`, HLS; H.264 and VP8 to 1920x1080 at 60, 8 bits;
  HEVC and VP9 to 4K, but to 1920x1080 (10 bits) on a model named with the word `HD`; AAC, MP3, Opus, Vorbis, FLAC,
  PCM; AC-3 and E-AC-3 `passthrough` (a TV without Dolby on its HDMI side is silent for them). AirPlay:
  `video/mp4`, `video/quicktime`, `audio/mpeg`, `audio/mp4`, `audio/aac`, `audio/wav`, HLS; H.264 and HEVC to 4K,
  but H.264 alone to 1920x1080 on an Apple TV before the 4K (a model `AppleTV<n>,<m>` with n below 6); AAC, ALAC,
  MP3, PCM; AC-3 and E-AC-3 `passthrough`; a device with no screen (a speaker) is not planned for. DLNA: the MIME
  types its `GetProtocolInfo` sink lists for `http-get` as `media_types`, `application/x-mpegurl` and
  `audio/x-mpegurl` taken as HLS, `video/x-mkv` as Matroska, `audio/x-ac3` and `audio/vnd.dolby.dd-raw` as AC-3;
  H.264 and HEVC to 4K; AAC and MP3, and AC-3 and E-AC-3 where the sink lists them. A sink that lists no HLS gets
  the file as it is, and a converted playlist is named to it as its sink names HLS, without byte seeking
  (`DLNA.ORG_OP=00`). HEVC goes in the pieces as `hvc1`, as Apple's players take it. A sender offers AVI
  (`video/x-msvideo`), FLV (`video/x-flv`), WMV and ASF (`video/x-ms-asf`) and MPEG program streams (`.mpg`,
  `.mpeg`, `.vob`: `video/mpeg`) as video like any other: the plan converts them for a TV that does not list them.
- **Who fetches.** `via:"direct"`: the receiver fetches from the internet itself (the sender may be switched off
  meanwhile). It must refuse links to loopback, link-local and private addresses other than the sender's own (a
  sender must not make the TV reach into its network), with `bad_link`. `headers` (only `Referer`, `User-Agent`,
  `Origin`, `Cookie`, `Authorization`; others are ignored) go with every request. `via:"sender"`: every link points at
  the sender's address, as for photos (section 4a): local files, or a stream the sender relays (a page behind a VPN, a
  site that needs the browser's cookies, Wi-Fi Direct). A relayed HLS playlist or DASH manifest comes with its links
  pointing at the sender too (a manifest gets a `BaseURL` of a folder the sender relays, as its pieces' names are
  templates). The sender serves HTTP/1.1 with `Range`, so the receiver can seek.
- **State.** The receiver owns the playback; a sender (and the page, the remote, a phone) only asks. `media_state`
  goes to the sender that started it on every change of `state`, `rate`, tracks or a seek, and every 5 s while
  playing; between them the sender moves `pos` on by `rate` × elapsed time. `"do":"state"` asks for one now. `by` says who caused the change (the
  remote or a `media_cmd`), so a sender can show "paused on the TV". `dur` is `null` for a live stream (`live:true`).
  While it waits for data in the middle of playing, the state is `loading` again, so a sender's clock stops too. A
  live stream ignores `start` and `seek` (the position a page's player had in its own window of it), and its `pos`
  is how far it has played since it started on this receiver.
- **The page.** A sender casting from a browser tab says which in `page`: the tab's `title` (by the text rule of
  "Cleaning `nav`" below, at most 200 code points) and its `icon` (the favicon, an `http`/`https` link only, at most
  2048 characters; with `via:"sender"` relayed like the media). The media's own `title` is then the video's name
  when the page names it (its episode, its MediaSession title), else the tab's title. The receiver shows the icon and
  the tab's title over the media's title (the title alone when they are the same); an icon it may not fetch (the
  rules of "Who fetches") or cannot decode is left out. Both are optional; an older receiver ignores `page`.
- **On the TV.** OK or Play/Pause toggles, left/right skip 10 s (held: the target moves on, 30 s steps after a while,
  and the seek happens when the key is let go), up shows the controls and hides them again, down opens the list of
  speeds, the menu key or a long OK opens speed, sound track and subtitles, Back stops. The controls hide after 3 s.
  When a video starts playing, and with up, a line under the controls says the subtitles (the one chosen or off,
  when there are any), the quality playing and the speed: `Subtitles: English  ·  1080p  ·  Speed 1×`.
- A new `media` replaces the one playing; with anything else on the screen, see "Who may take the screen" in
  section 4. Subtitles from
  `subs` are fetched under the same rules as the media; WebVTT, SubRip and ASS/SSA (text only) are understood, and
  the picture formats the welcome lists in `sub_types` (a Matroska file each).

### Episodes: previous and next

A sender that knows where the video sits in a series (a page's player with a list of episodes: browser extension)
says so, and the receiver offers the previous and the next episode. The sender switches; the receiver only asks.

```
sender   → "nav" in "media", or later, whenever it changes (the list came after the cast began):
           {"t":"media_nav","nav":{"show":"...","season":1,"episode":5,"title":"...",
                                   "prev":{"season":1,"episode":4,"title":"..."}|null,
                                   "next":{"season":2,"episode":1,"title":"..."}|null,
                                   "outro_at":1280.0,"by":"kodik"}}
receiver → {"t":"media_go","to":"next"|"prev"}
sender   → a new {"t":"media",...} (the other episode, from 0:00, with its own "nav")
           or {"t":"error","code":"nav_failed","for":"media_go","detail":"..."}
```

- **`nav`.** Every field may be left out. `season` and `episode` are numbers (an episode may be 12.5, a recap);
  `title` is the episode's own name; `show` the series'. `prev` and `next` are `null` or absent when there is no
  such episode (the first, the last one): the receiver offers only what is there. `outro_at` (s) is where the end
  credits begin, when the site knows it. `by` names who found it (a player or a site, for reports only).
  `"nav":null` in `media_nav` takes the offer away. A `media` without `nav` has none; a new `media` replaces it.
- **Cleaning `nav`.** Every side (the extension, luchd, Mac, Windows, the TV) cleans a `nav` it takes in or sends by
  one rule, so all show the same. Kept are only `show`, `title` and `by` (strings), `season`, `episode` and
  `outro_at` (numbers), and `prev` and `next`: each an object of only `season`, `episode` (numbers) and `title`
  (string), or `null` when it is not an object. Every other field, at any depth, is dropped, and so is a field
  whose value fails its rule. A number is a JSON number (a numeric string is not), finite, 0 to 2^53 − 1. In a
  text each C0 (U+0000–001F) and C1 (U+007F–009F) control, U+2028, U+2029, U+200B–200D, U+2060–2065, U+FEFF,
  U+FFF9–FFFB and each bidi control (U+202A–202E, U+2066–2069, U+200E, U+200F, U+061C) becomes a space; then runs
  of white space (Unicode White_Space) become one space and the ends are trimmed; then the text is cut to 200
  Unicode code points (never inside a surrogate pair) and trimmed again, so it never ends in a space; a text left
  empty is dropped. `by` is lowercased and dropped unless it then matches `^[a-z0-9_.-]{1,40}$`. The `detail` of a
  `nav_failed` follows the same text rule, cut to 300 code points.
- **On the TV.** Under the controls a second row: "◀ Previous episode" and "Next episode ▶" with their titles, only
  those that exist; up and down move between the rows, OK picks; the remote's previous and next keys do the same.
  Near the end (at `outro_at`, else 30 s before the end of a video longer than two minutes; an `outro_at` before
  half the video or past its end is ignored, and with the length unknown one before 60 s) a card says "Next
  episode in N…" for 10 s, with Cancel (Back or OK on it), the count held while the video does not play (paused,
  buffering); then, or at the end, the receiver asks for the next one. Without `nav.next` the end is as before.
  Titles are shown on one line.
- **`media_go`** goes only when `nav` has that side. The receiver says "Switching…" and keeps what plays until a
  new `media` comes. It gives up after 40 s, or at once on `nav_failed`, says that the episode could not be switched,
  and goes on (or ends, after the end). A sender that cannot switch (the page closed, the browser gone) answers
  `nav_failed`; a sender in the middle (luchd for the browser) answers so itself when nothing came within 30 s.
- An older receiver answers `media_nav` with `{"t":"error","code":"unknown","for":"media_nav"}` and ignores `nav`
  in `media`: the sender sends no more `media_nav` to it.

## 4c. Sleep

```
sender   → {"t":"sleep"}
receiver → {"t":"sleeping"}               then the TV goes to standby, as with the remote's power key
           or {"t":"error","code":"sleep_unavailable","for":"sleep","sleep":"off"|"no"}
```

`welcome` carries `"sleep"`: `"on"` (works), `"off"` (the person has not turned it on: Android lets an app put the
screen to sleep only through an accessibility service, which the receiver asks for once) or `"no"` (before Android 9).
Waking a TV that is off, through a receiver that is on: section 4l.

## 4d. Sound only, now playing and media keys

A sender plays its sound on the receiver like a speaker: `start` with `"mode":"audio"` and an `audio` block, no
`video` (section 4), in either sound format (`audio/opus` or `audio/pcm`, section 4). The receiver lists `"audio"` in `modes` when it can, answers `ready` as usual (`video_port` may
be ignored) and shows what plays instead of a picture, or nothing at all on a device without a screen.

```
sender   → {"t":"now_playing","title":"...","artist":"...","album":"...","app":"Spotify","art":"<sender link>",
            "state":"playing"|"paused"|"stopped","pos":12.5,"dur":215.0,"can":["play_pause","next","previous","seek"]}
receiver → {"t":"media_key","key":"play_pause"|"play"|"pause"|"next"|"previous"|"seek_forward"|"seek_back"|"stop"}
```

- `now_playing` may come at any time while a session runs (sound only or mirroring), whenever the sender's player
  changes; every field may be left out. `art` follows the photo rules (section 4a: a link on the sender).
- `media_key`: what the remote asks for when the sender's player is the one to obey: the media keys during any
  session, and in sound only also OK (play_pause) and left/right (previous/next). A sender passes it to its own
  player (MPRIS on Linux) and sends a fresh `now_playing`. The receiver never sends it while it plays `media` itself:
  then its own player obeys.

## 4e. Volume

```
sender   → {"t":"volume","level":0..100}  or {"t":"volume","step":1|-1}  or {"t":"volume","muted":true|false}
receiver → {"t":"volume","level":N,"muted":B}         its music volume now: after a change from either side
```

`welcome` carries the same `"volume":{"level":N,"muted":B}` when the receiver lets apps set its volume, and leaves it
out when it does not (some TVs keep the volume in the amplifier, out of Android's reach). Older receivers sent
`"volume":null` then: read it as left out.

**The TV's levels next to its name.** A sender shows each TV's volume, and its battery when it has one and it is not
full, in its menu or list as soon as it opens, not only after its person changed something:

```
receiver → {"t":"device","battery":N,"charging":B}    the battery now: after its percent or the cable changed
```

- *Where they come from.* `welcome.volume` and `welcome.hw.device` (`battery`, absent without a battery;
  `charging`, section 5). The receiver sends `volume` (above) and `device` to every connected sender whenever they
  change, in a session or not: `device` on every percent the battery moves and at once when the cable goes in or
  out, never for the battery broadcast's other news; no `battery` in it without a battery. In a session `stats`
  repeats them too (section 5): the last one heard of any of these wins.
- *The short query.* When its menu, tray or popup opens, a sender asks the Luch TVs it lists with the probe hello
  of section 1b (`"probe":true`; the TV shows nothing, keeps nothing and runs no bench) on the plain port, or on the
  TLS port with its pin for a paired TV, and reads the welcome. Every hello of the query is a probe hello. The
  connections go out together; each is given 1.5 s in all, connecting and the welcome together, then `bye`. The
  menu never waits for them: it opens with what the sender knew (its last query, its discovery's welcome, a
  session's messages) and fills in each answer as it comes; a sender whose list is asked for by a program (a
  browser's popup, `luchctl list`) answers at once with what it knows and sends the answers after it as they come.
- *Whom it asks* (luch-parity's `spec/levels.json`, `ask`, holds every sender to it). A TV is asked only when all of:
  - this sender is not connected to it and not sending to it: a session's own messages keep it current;
  - it speaks the probe: its last welcome carried `tls_port`, or its mDNS TXT `tls` (section 1a). One without
    (older than 0.5) takes a probe hello for a real one, says "connected" and runs its bench: it is not asked, and
    shows what discovery or a session told;
  - it was not asked in the last 5 s, answered or not, so that a menu opened again and again, a mouse moving over a
    tray icon or a program listing in a loop do not knock on a TV more than once in 5 s.
- *What a later line changes.* The sender keeps each value it read until a good one replaces it: the volume's
  `level`, `muted`, the `battery` and `charging`, each on its own. A field missing or of the wrong type (`level`
  and `battery` numbers, `muted` and `charging` booleans) changes nothing, in a welcome as in a pushed line: a
  welcome without `volume`, a `volume` with only `muted` (which changes the mute alone), a `device` whose `battery`
  is not a number all keep what was there. Before anything was heard `muted` and `charging` are false; the volume
  is shown only once a `level` was heard, the battery only once a `battery` was.
- *A TV that does not answer.* A query that fails (no connection, or no welcome in its 1.5 s) leaves the values as
  they are while they are less than 2 minutes old (from the last line that changed or confirmed any of them); a
  failed query with older values clears them, and the TV shows nothing next to its name until it answers again.
  It is not asked again before its 5 s are up.
- *Other TVs.* A Google Cast TV: `volume.level` (0..1) and `volume.muted` of its `RECEIVER_STATUS`, from a
  `GET_STATUS` when the menu opens and from every status it sends in a cast. A DLNA renderer with
  RenderingControl: `GetVolume` (`CurrentVolume`, 0..100) and `GetMute` (`CurrentMute`, `1`/`true` is muted) of
  channel `Master`. Neither has a battery. A TV or way that tells nothing shows nothing.
- *How it reads,* the same text on every sender (luch-parity's `spec/levels.json` holds them to it). The volume: the
  level rounded to a whole percent (halves up) and held to 0..100, after 🔊, or after 🔇 when muted: `🔊 35%`,
  `🔇 35%`. The battery, only when `battery` is present and below 100% (rounded and held to 0..100 as the
  volume is; a full one, charging or not, shows nothing): 🔌 when `charging`, else 🪫 at 20% or less, else 🔋:
  `🔋 80%`, `🔌 80%`, `🪫 15%`. Both: volume first, ` · ` between: `🔊 35% · 🔋 80%`. Where the system has no 🪫
  (U+1FAAB, Emoji 14: Android before 13, Windows 10) the low battery reads `🔋 15% !` instead. The battery is
  shown below 100% whatever "Watch the TV's heat" says: that switch is for the heat badge and the warnings
  (section 5).

## 4f. The TV's own apps

Some links play better in the TV's own app than as a stream: the app has the person's account, and the site hides
its stream from a browser. The receiver lists the apps it knows and has in `welcome` as `"apps":["youtube"]`.

```
sender   → {"t":"open_app","app":"youtube","id":"<video id>","start":<s>}
receiver → {"t":"app_opened","app":"youtube"}   or {"t":"error","code":"no_app"|"bad_id"|"screen_not_shown","for":"open_app"}
```

`youtube`: `id` is the video id (`v=` of a watch link, the path of a youtu.be link). The app then plays on its own,
outside Luch: there is no `media_state` for it. Every paired device still sees it as the TV's show (4o, kind `app`, the app's name as `title`),
from when the app was started until a stop, another show, or the TV's screen going off. The TV does not see the
person leave the app with the remote, so the show of an app may stay listed after that until one of those, and any
paired device may stop it.

## 4g. Documents

```
sender   → {"t":"doc","url":"<sender link>","mime":"application/pdf","name":"...","page":0}
receiver → {"t":"doc_ready","pages":N}    or {"t":"error","code":"doc_failed"|"busy"|"screen_not_shown","for":"doc","detail":"..."}
either   → {"t":"doc_page","page":n}      the receiver after every turn of a page, the sender to turn one
either   → {"t":"stop"}
```

PDF only: a sender turns other documents (text, office files, code) into PDF first. The link follows the photo
rules (section 4a). The receiver draws each page sharp at its own resolution. On the TV, left/right turn the page,
OK switches between the whole page and the page's width (then up/down scroll), Back stops. A presentation clicker
plugged into the TV works too: Page Up/Down turn the page, B or `.` blank the screen (below), F5 and Escape (its
start button) bring the picture back and never close the document.

## 4h. Pointer, ink and a blank screen

A presenter points at and draws on what is shown: a document page, a photo, a video, a mirrored screen. The
receiver draws the pointer and the ink itself, over the picture, at its own resolution: they stay sharp on a 4K TV,
add no encoding delay and never end up in the video. The receiver lists `"ink"` in `modes` when it can.

```
sender   → {"t":"pointer","x":0.42,"y":0.31}           the laser pointer at that point; shown if it was hidden
sender   → {"t":"pointer","show":false}                hides it
sender   → {"t":"ink","do":"stroke","id":7,"color":"#e53935","width":0.004,"points":[x0,y0,x1,y1,...]}
sender   → {"t":"ink","do":"stroke","id":7,"points":[...]}   more points of stroke 7, while it is being drawn
sender   → {"t":"ink","do":"undo"}                     takes the newest stroke away
sender   → {"t":"ink","do":"clear"}                    takes all strokes of what is shown away
either   → {"t":"blank","on":true|false}               the screen black (or back), as the B key of a clicker
```

- **Where.** `x` and `y` are fractions of the picture shown, from its top left corner: the PDF page, the photo, the
  video frame, the mirrored screen; not of the TV's screen. The receiver maps them to wherever the picture is drawn
  now (bars, a zoomed or scrolled page, a cropped mirror), so a sender never needs to know the TV's layout. Values
  outside 0..1 are clamped. `width` is a fraction of the picture's width (0.004 is about 8 px on a 1080p screen).
- **Ink.** `color` is `#rrggbb` or `#rrggbbaa` (a highlighter is translucent). A stroke whose `id` the receiver has
  already got gets the new points appended; `color` and `width` are only read the first time. A stroke is drawn as it
  arrives, so a sender sends the points of a stroke being drawn every 30 ms or so, not at its end. At most 2000
  points per message and 20000 per stroke, 500 strokes per page; the oldest stroke goes first.
- **Per page.** Strokes belong to the page or photo they were drawn on: turning away and back shows them again.
  They are kept until the document, photos or session end. A video or a mirrored screen has one layer.
- **Pointer moves** are coalesced by the sender: at most one every 16 ms (the TV's frame), always the newest
  position and always the last one. The receiver only keeps the newest position and draws it at the next frame;
  nothing is queued, so a slow network never makes the pointer trail behind.
- **Blank.** The receiver covers the screen with black; the pointer and the ink are hidden too. It sends `blank`
  back after every change, whoever made it (a clicker on the TV, or the sender). Turning the page ends it.
- Only the sender of what is shown may point and draw; messages from others, or while nothing is shown, are ignored.
  None of these messages is answered (they are frequent), except by an older receiver with `unknown`: a sender
  checks `modes` for `"ink"` first.

## 4i. Input: the receiver drives the sender

During a mirroring session the receiver's touch screen, stylus, keyboard, mouse and gamepads can control the
sender: a tablet showing a laptop's desktop, a TV with a keyboard or a gamepad plugged in. The sender's person
decides first.

```
receiver → welcome … "input":["touch","stylus","keyboard","mouse","gamepad"],"touch_points":10,"input_sealed":true
sender   → hello  … "want":[…,"input"]
receiver → {"t":"input_request","devices":["touch"]}
sender   → {"t":"input","grant":"once"|"always","token":"<16 hex digits>","accept":["touch","pointer","keyboard","gamepad","pen"],
            "area":[2560,1440],"sealed":true}
           or {"t":"input","grant":"no"}
sender   → {"t":"input","grant":"off"}            control taken back during the session
```

- **Capabilities.** `input` in the welcome lists what the receiver can capture at all (`touch` for a touch screen,
  `stylus` when a stylus has been seen or the screen takes one, `keyboard`, `mouse`, `gamepad` for what is plugged in
  now or can be). A sender that can inject input says `"input"` in its hello's `want`; without it the receiver never
  asks and keeps its touch screen for its own controls.
- **Asking.** The receiver sends `input_request` the first time the person uses a device of a kind in a session
  (the first touch on the picture, the first key of a keyboard), and again for a kind not asked for before. Input is
  not sent before a grant; what is done meanwhile is dropped. The sender asks its person ("May Living room TV
  control this computer?": allow once / always / no). `always` is remembered per receiver `id`: the next session's
  grant comes right after `ready`, without a request. `no` holds for the session: the receiver asks no more.
- **The grant.** `token` goes into every input datagram; `accept` is what the sender can inject now (a sender
  that has no touch screen device turns touches into the pointer itself; `pen` with pressure needs uinput on Linux,
  see luch-linux `docs/input.md`). `area` is the size of the shown area in the sender's logical pixels, for relative
  motion. `sealed`: the sender takes sealed input (version 1, below). A grant ends with the session.
- **The remote stays the receiver's.** Keys of the TV remote (D-pad, OK, Back, Home, media keys) keep their meaning
  on the receiver; only full keyboards, mice, gamepads, the touch screen and the stylus go to the sender. Back from
  the system (a phone's gesture or button) still ends the session.

**Datagrams.** Input goes as UDP from the receiver's video socket to the address and port the video comes from: the
sender's firewall lets it in as the answer of a flow it opened, no port is added to `ready`, and the VPN rules of
section 2 hold by themselves. The receiver marks it DSCP EF (the Wi-Fi voice queue). The first byte is the kind,
as in section 4, but the header is the input one:

| Offset | Size | Field |
|---|---|---|
| 0 | u8 | kind: 3 input |
| 1 | u8 | version: 0 in the clear, 1 sealed (below) |
| 2 | u16 | reserved, 0 |
| 4 | u32 | packet sequence, +1 per packet; older or repeated ones are dropped (compared with wrap-around) |
| 8 | u32 | time of the newest change in it, µs on the receiver's clock (low 32 bits) |
| 12 | u64 | token from the grant (16 hex digits = 8 bytes, big-endian) |
| 20 | … | records: u8 type, u8 length of what follows, then that many bytes; unknown types are skipped. Version 1: the records sealed, then the 16-byte GCM tag |

All numbers are big-endian. Positions are normalized to the picture: `x`, `y` are 0…65535 from the left/top edge
to the right/bottom edge of the video frame as sent (the receiver's own bars and crop are taken out). The records
carry **state, not events**, so a lost datagram loses nothing but one in-between position:

| Type | Record | Payload |
|---|---|---|
| 1 | touch | u8 n, then n × {u8 id, u8 tool, u16 x, u16 y, u16 pressure}: every contact that is down now. `id` stays the same while a contact is down (0…15). `tool`: 1 finger, 2 stylus, 3 eraser; +0x40 the stylus's button is held, +0x80 hovering (near the screen, not touching). `pressure` 0…65535, 0 when unknown. n = 0: everything is up. |
| 2 | pointer | u8 buttons (bit 0 left, 1 right, 2 middle, 3 back, 4 forward), u8 flags (bit 0 `x`/`y` valid, bit 1 the wheel is smooth: a touchpad), u16 x, u16 y, i32 rel x, i32 rel y (running totals of relative motion since the session began, 1/16 of a logical pixel of `area`), i32 wheel y, i32 wheel x (running totals, 120 per wheel notch, positive = down / right) |
| 3 | keys | u16 number of the first event, u8 n, n × {u16 code, u8 1 down / 0 up}, then u8 h, h × u16 code held now. Codes are Linux evdev `KEY_*`/`BTN_*` numbers. |
| 4 | gamepad | u8 index (0…3), u8 flags (bit 0 connected; 0 = unplugged), u32 buttons, i16 left x, left y, right x, right y (−32768…32767, y positive down), u16 left trigger, right trigger (0…65535) |
| 5 | pen | u8 n, then n × {u8 id, u8 valid, i16 tilt x, i16 tilt y, u16 rotation, u16 distance, u8 buttons}: `id` is the type-1 contact it adds to. `valid` bits: 0 tilt, 1 rotation, 2 distance, 3 buttons. `tilt x`/`tilt y`: the pen's tilt from the screen's normal towards +x (right) / +y (down), hundredths of a degree, −9000…9000 (the convention of Linux `ABS_TILT_X/Y`, Windows `tiltX/tiltY`, W3C PointerEvent `tiltX/tiltY`). `rotation`: the barrel's rotation about its own axis, hundredths of a degree 0…35999 (Apple Pencil Pro roll, Wacom Art Pen). `distance`: height above the screen while hovering, 0 touching … 65535 at the edge of detection. `buttons`: bit 0 barrel button (same as type 1's +0x40), bit 1 second barrel button, bit 2 squeeze (Apple Pencil Pro), bit 3 double-tap (a 100 ms pulse). |

- **Running totals and event numbers** make loss harmless: the sender moves the pointer by the difference to the
  last totals it saw, and applies key events whose number is newer than the last it applied (u16, wrap-around).
  The receiver repeats each key event in every datagram for 300 ms (at most 32 events); `held` heals the rest: the
  sender releases a key it holds that is not listed, but presses none from it. Key repeat is the sender's own.
- **Gamepad buttons**: bit 0 A (south), 1 B (east), 2 X (west), 3 Y (north), 4 back/select, 5 guide, 6 start,
  7 left stick, 8 right stick, 9 left shoulder, 10 right shoulder, 11 D-pad up, 12 down, 13 left, 14 right (the SDL
  order).
- **When.** A datagram goes out on every change, at once (the newest state replaces one not yet sent: no queue).
  While anything is held or moving (a contact, a button, a key, a gamepad off centre) the state is sent again every
  50 ms, and three more times after everything is let go. Each datagram carries every record of a device used in
  the session (several gamepad records when several are plugged in).
- **The pen.** Record 1 keeps the stylus's position, pressure, tool, button and hover flag; record 5 carries the rest
  for the contacts of type 1 that are a stylus or eraser. Senders that do not know type 5 skip it (unknown types are
  skipped already).
- **The sender's watchdog.** No datagram for 500 ms while something is held: everything is let go (the Wi-Fi went,
  the receiver crashed). A datagram from another address or port, with a wrong token or before the grant, is dropped.
- The token keeps out a blind injection on the LAN. It reaches the sender over the control channel, which is TLS on
  the TLS port (section 3a) and in the clear only on the plain port of older senders; a version-0 datagram itself
  is readable on the LAN, token and keys typed alike. Sealed input (below) closes that.

**Sealed input (version 1).** Input in the clear lets keystrokes typed on the receiver (passwords) cross the LAN
readable. With sealed media (a `key` in `ready`, section 4) input is sealed too:

- A receiver that can seal input lists `"input_sealed":true` in its welcome. The sender says it takes sealed input in
  its grant, `"sealed":true`, only when the receiver's welcome lists `input_sealed` and the session has a `key`.
- A receiver that sees `"sealed":true` sends **version 1** datagrams: the 20-byte header as above (kind 3, version 1,
  reserved, sequence, time, token), then the records sealed with AES-128-GCM under the session's media `key`, then
  the 16-byte GCM tag. Nonce (12 bytes): `0x83 | 0 0 0 | input packet sequence (u32, big-endian) | 0 0 0 0`. Media
  nonces start with the media kind 1…3 (section 4, "Sealed media (v1)"); 0x83 (high bit = receiver → sender, low
  bits = input) can never equal one under the same key, and the input sequence never repeats within a session.
  AAD: the 20-byte input header exactly as sent (version byte = 1). A datagram that does not open is dropped (it is
  not counted for the 500 ms watchdog).
- A sender that granted `"sealed":true` drops version-0 datagrams in that session (no downgrade) and drops a
  version-1 datagram whose tag does not verify. A receiver that did not see `"sealed":true` (an older sender) sends
  version 0 as before. An older receiver ignores the unknown grant field and sends version 0: a sender that wants
  sealed input would then get nothing usable, hence it asks only a receiver whose welcome lists `input_sealed`.

Known vector (checked with Java's and Node's (OpenSSL) AES-GCM; the Android receiver's `InputSealedTest`):

```
key      000102030405060708090a0b0c0d0e0f
header   03 01 0000 00000000 00012345 0123456789abcdef       kind 3, version 1, sequence 0, time 0x12345, token
records  01 09 01 00 42 8000 4000 c000                        touch: 1 contact, id 0, stylus + button, x, y, pressure
         05 0c 01 00 0d 0bb8 fc18 0000 0000 01                pen: id 0, valid tilt|distance|buttons, tilt x 30.00°,
                                                              tilt y −10.00°, rotation 0, distance 0, barrel button
nonce    83 000000 00000000 00000000
AAD      the header (20 bytes)
sealed   eec1a2af2f230475c0202de8e605a11d332331b6da28a45621
tag      508ed90b0203a282fcd9665ec82e2f92
datagram 0301000000000000000123450123456789abcdef eec1a2af2f230475c0202de8e605a11d332331b6da28a45621
         508ed90b0203a282fcd9665ec82e2f92
```

**The pen on each platform** (record 5):

- Receivers. iPad + Apple Pencil: `force`/`maximumPossibleForce` → type-1 pressure; `altitudeAngle` +
  `azimuthAngle(in:)` → tilt x/y (tiltX = atan2(cos(az)·cos(alt), sin(alt)), tiltY = atan2(sin(az)·cos(alt),
  sin(alt)), in degrees × 100; check the sign against the picture's axes); `rollAngle` (iPadOS 17.5+, Pencil Pro) →
  rotation; hover (UIHoverGestureRecognizer, `zOffset` on iPad Pro M2+/M4) → type-1 hover flag + distance; squeeze
  and double-tap (UIPencilInteraction) → buttons bits 2/3. Coalesced and predicted touches: send the newest real
  sample each datagram, but use coalesced samples so no stroke detail is lost between datagrams (send at the display
  rate, 120 Hz on ProMotion, or every change). Android: MotionEvent `AXIS_TILT` + `AXIS_ORIENTATION` → tilt x/y;
  `AXIS_DISTANCE` → distance; `BUTTON_STYLUS_PRIMARY`/`SECONDARY` → buttons. Mac receiver: a Wacom-style tablet's
  NSEvent tilt/rotation if one is used in the window.
- Senders. Linux luchd (uinput pen device): `ABS_PRESSURE`, `ABS_TILT_X`/`ABS_TILT_Y` (with resolution so −90…90°),
  `ABS_DISTANCE`, `ABS_WHEEL` or `ABS_Z` for rotation (whichever libinput maps to tablet tool rotation; libinput uses
  `ABS_Z` for rotation on the Wacom Art Pen: check), `BTN_TOOL_PEN`/`BTN_TOOL_RUBBER`, `BTN_TOUCH`,
  `BTN_STYLUS`/`BTN_STYLUS2`; a proper `INPUT_PROP_DIRECT` tablet so GNOME/KDE treat it as a pen (libinput tablet
  tool), mapped to the shown monitor/window area; pressure over the full 16-bit range, not 4095. Mac sender: CGEvent
  tablet pointer/proximity events (kCGTabletEvent… pressure, tiltX/Y −1…1, rotation) so Krita, Affinity and
  Photoshop see a real pen. Windows sender: `InjectSyntheticPointerInput` with `PT_PEN` (pressure 0…1024,
  tiltX/tiltY −90…90, rotation 0…359, `PEN_FLAG_BARREL`/`ERASER`, hover via `POINTER_FLAG_INRANGE` without
  `INCONTACT`).

**On the receiver** (Android): *direct* mode puts a touch where it is seen (real multitouch, the stylus with its
pressure, and record 5 from `AXIS_TILT` + `AXIS_ORIENTATION` as tilt x/y, `AXIS_DISTANCE` scaled to its range as
distance, `BUTTON_STYLUS_PRIMARY`/`SECONDARY` as buttons; Android has no barrel rotation); *touchpad* mode moves the pointer by finger motion (`rel`), a tap clicks, a two-finger tap right-clicks, two
fingers scroll (`wheel`, smooth), a tap and then a drag holds the left button. A mouse is captured (Android 8+) and
sends relative motion, so only the sender's cursor (in the picture) is seen; before Android 8 its position goes as
`x`/`y`. A three-finger tap opens the receiver's own panel, where the mode is chosen.

**On the sender** (Android phone, Android 7+): its hello says `"input"` only where an accessibility service can make
gestures (`dispatchGesture`, Android 7). Injecting goes through Luch's own accessibility service, "Luch: control
from a TV" (`ControlService`: gestures, Back/Home and typing; no events, and of the windows only the text field with
the input focus), which the person turns on once in Settings › Accessibility, after the app's own disclosure of
what it does (`ControlDisclosure`, docs/play-accessibility.md). On `input_request` with the service off the phone answers `"grant":"no"` and says
why in a notification: "<TV> cannot control this phone", "Turn on “Luch: control from a TV” in Settings ›
Accessibility, then show the screen again." (before Android 7: "This phone has Android older than 7, where no app can
tap or swipe on the screen: it cannot be controlled from a TV."). With it on, the person is asked "May <TV> control
this phone?" (allow once / always / no). The grant accepts `touch`, `pointer` and `keyboard`, `area` is the screen in
dp, `sealed` as above. The datagrams are read off the mirror's video socket and tracked as luchd does; one contact at
a time is a stroke (the first finger, the stylus touching, or the pointer with its left button held; continued as it
moves on Android 8+, made at its release on Android 7), the right and back buttons, Esc and the Back key are Back,
the Home key is Home, the wheel and two-finger scrolling are swipes. Keys type into the focused text field
(`KeyText`, `TextEdit`): the US layout with Shift and Caps Lock, Backspace, Delete, arrows (Shift selects), Home, End,
Enter (a new line in a multi-line field, the field's Enter action in a one-line one, Android 11+), Tab (the next
field), Ctrl+A/C/X/V; held keys repeat on the phone. Other layouts and dead keys are not typed; in a password field Luch
types from what it typed there itself (the field's own text cannot be read). Each key sets the field's whole text (spans
and the app's undo history do not survive), read fresh from the field (`refresh`); the selection Luch set keeps its
direction for Shift. Before Android 8 an empty field reads as its hint, so typing into it starts after the hint, and a
password field typed in otherwise (pasted into) starts again from empty at Luch's next key. The question comes up in a
task of its own, so answering it from another app goes back to that app. The phone draws no pointer of its own, so while
the TV's pointer is used the service draws a small arrow in an accessibility overlay (not
touchable), which the mirrored picture shows. A new `ready` (a new size) is granted again under a new token. The
service turned off while control is granted: `{"t":"input","grant":"off"}`, everything let go, and the same
notification; a later `input_request` asks again. While a show moves to another TV (4p) the new session's input has
control; if the move fails, the old session's comes back.

Not covered (yet): a phone as the controller of a TV session (the reverse direction) and input from the web receiver.

## 4j. Latency lab

To measure photon-to-photon latency a person films the computer's screen and the TV in one shot with a phone at
240 fps (luch-linux, `docs/latency-lab.md`). The computer shows a pattern that counts its refreshes; the TV shows it
mirrored and draws a pattern of its own over the picture, so the camera also sees the TV's own refresh.

```
sender   → {"t":"latency","on":true}           the receiver draws its pattern over the mirror screen
sender   → {"t":"latency","on":false}          and takes it away
```

- The receiver lists `"latency"` in `modes` (welcome). The flag holds for the sender that sent it, also when it comes
  before `start` or between sessions, until `"on":false` or that sender's control connection closes. No answer.
- While it is on, the receiver hides anything it draws in the top left corner (the statistics): the computer's
  pattern comes out there.

**Pattern.** In units of the QR code's side `S`, the QR code's top-left corner at (0,0), y down; the reference is
`luch-latency/src/pattern.rs` in luch-linux.

| Part | Where |
|---|---|
| White box | x −0.15 … 1.55, y −0.15 … 2.2 |
| QR code (without its quiet zone; the box gives it one) | 0 … 1 both ways |
| Cells 0–6 | row y 1.15 … 1.55, cell `i` at x 0.2·i … 0.2·(i+1) |
| Cells 7–13 | row y 1.65 … 2.05, cell `i` at x 0.2·(i−7) … 0.2·(i−6) |

Cell 0 is always white, cell 1 always black; cells 2–13 are the bits of the Gray code `g = c ^ (c >> 1)` of the
12-bit counter `c`, highest first, black for 1. The counter goes up by one per refresh of that screen, and by more
when a refresh was missed (it is a clock: `round(Δt / period)`), modulo 4096. A big decimal counter for people may be
drawn outside the box.

The QR code is byte mode, error correction L, the smallest version that holds the text, mask 0; its text is
`LUCH1;R;key=value;...` (values without `;`, empty ones left out):

| Key | Receiver |
|---|---|
| `v` | app version |
| `mo` | manufacturer and model |
| `a` | Android version |
| `d` | video decoder in use |
| `dm` | display mode, `WxH@Hz` |
| `hz` | refresh as measured by the receiver's frame callbacks |
| `s` | the picture surface, `WxH@HzHz` |
| `g` | `1` when the low-latency display mode was asked for |

The receiver draws its pattern with `S` = 0.3 of the screen's shorter side (its height on a TV; the width on a phone
held upright, where the height would push the box off the screen), the box 0.03 of that side from the right and
bottom edges. The sender's page (`LUCH1;S;...`) puts its own at the left with `S` = 0.38, so on a 16:9 TV the two
never overlap, whatever the computer's screen shape.

## 4k. Sync: several devices, one time

A sender can play to a group: a TV for the picture and another receiver as its speaker, or several TVs and speakers
at once. Every device presents each frame at `pts + D` on the sender's clock; D is the same for all and comes in every
packet, so a change of D hits the same frame everywhere. The design and its numbers: luch-linux
`docs/research/sync-multiroom.md`.

```
receiver → welcome adds "sync":{"v":1,"clock":true,"probe":true,"mic":false}
sender   → start adds  "group":{"id":"<uuid>","timeline":<u32>,"role":"video"|"audio"|"both",
                                "mode":"interactive"|"watch","tolerance_ms":20,"offset_ms":<signed>}
receiver → stats adds  "clock":{"err_us":N,"skew_ppm":F,"rtt_us":N},"need_ms":F,"sync_err_ms":F,
                       "out":{"audio_ms":F,"audio_src":"timestamp"|"head","video_ms":F,"route":"builtin"|"hdmi"|
                              "hdmi_arc"|"bluetooth"|"usb"|"line"|"other"|"unknown","video_pts_ms":F,
                              "video_err_ms":F,"audio_resyncs":N,"audio_concealed":N}
                       (out.audio_concealed: lost sound frames stood in for, section 4; in every session with sound)
sender   → {"t":"offset","ms":<signed>}       this receiver's own correction, at once (a slider, a calibration)
```

- **Only with a group.** A receiver asks for the clock only when `start` has a `group`; a sender without one never
  sees a kind 3 packet. A sender writes D > 0 only to receivers whose welcome has `sync`; older receivers read the
  header as before and play at once. Packets with D = 0 are presented as soon as possible, as before, also in a group.
- `role`: what this receiver presents; the sender sends only those streams. `offset_ms` (positive = later) is this
  receiver's own correction, kept by the sender per receiver and output route. `timeline` is a random number per sender
  pipeline; flags bit3 marks the first packets after its pts base restarted.
- **Clock (kind 3).** The receiver sends requests to the address and port the media comes from, on the audio socket
  when it has one, else on the video one: 16 requests 30 ms apart at the start, then 4 a second, a burst again after
  3 s without a reply. The 24-byte header has kind 3, `seq` = the request's number, `pts` = the low 32 bits of t1,
  `length` = the payload's bytes; the payload is big-endian:

  ```
  request (receiver → sender)          u64 t1                 receiver µs, its monotonic clock
  reply   (sender → receiver, bit4)    u64 t1, u64 t2, u64 t3  t2 received, t3 sent: the pts clock, µs, 64-bit
  ```

  The sender answers every request it can parse at once, on the same socket, and keeps no state. Its pts clock is the
  one the media's pts are on (pipeline running time), in full 64 bits; a receiver unwraps the header's 32-bit pts to
  the value nearest its estimate of the sender's clock now.
- **Stats.** `clock.err_us`: half the best round trip plus the fit's residual. `need_ms`: what D must at least be for
  this receiver: p99 of its packets' lag behind their pts over the last seconds, plus its own output path, plus 3 ms.
  `sync_err_ms`: the median of presented − due over the last second (the sound's when it plays sound, else the
  picture's; `out.video_err_ms` is the picture's). `out.audio_ms`: arrival (scheduled: decode plus the track) to the
  ear, from `AudioTrack.getTimestamp` (`audio_src` `timestamp`) or the playback head and a 20 ms guess (`head`);
  `out.video_ms`: decoder input to the display, from the render callbacks (none before Android 6, and some 6.0 and 7.x
  systems never call them: decode time plus a refresh period there, and no `video_pts_ms` or `video_err_ms`);
  `out.video_pts_ms`: pts to the display, what an interactive sender waits the sound for.
- **D.** Watching: one D for all, the largest `need_ms` plus 2 ms, at least 150 ms; it rises at once and falls by 1 ms
  a second after 30 s well below. Interactive: the picture at once (D = 0 on video packets) and the sound at the later
  of its own need and the TVs' `video_pts_ms`; only a speaker slower than the picture plus `tolerance_ms` holds the
  picture, by the excess.
- **Calibration.** What the platform cannot see (an ARC soundbar's DSP, a projector's processing) is measured by
  sound: during a group session each member plays 2–6 kHz log sweeps, one at a time, the sender's microphone
  records, and the sender sets `offset` so that all arrive together.

  ```
  sender   → {"t":"probe","id":"..","at":<pts µs>,"signal":"sweep","f0":2000,"f1":6000,"ms":200,"n":4,
              "gap_ms":500,"gain":0.3}
  receiver → {"t":"probe_done","id":"..","played":[<sender µs> ×n],"src":"timestamp"|"head"}
             or {"t":"error","for":"probe","id":"..","code":"not_playing"|"probe_off"|"not_synced"|"late"|
                 "bad_request","detail":".."}
  ```

  - `at` is a pts of the audio stream: sweep i is put into the scheduled sound at pts `at + i·(ms + gap_ms)·1000`,
    replacing the program sound (crossfaded over the sweep's own 5 ms raised-cosine fades), at `gain` of full scale
    (at most 0.5). So it is heard like the program sound of that pts: at `local(pts + D) + offset`, D the audio
    packets' own. Leave room: `at` must still be ahead of what the receiver has written (D plus a little), else
    `late`; more than 30 s ahead is `bad_request`.
  - `played[i]`: the sender's µs at which sweep i's first sample reaches the DAC by the receiver's own reckoning when
    it was written (the track's timestamps, `src` `timestamp`; or the playback head and a 20 ms guess, `head`: trust
    it less), offset included: about `pts + D + offset`. `probe_done` comes once the last sweep has been heard.
  - The sender takes `c = median(heard − played)` per receiver (all `n` sweeps trusted, within 0.5 ms): what lies
    after the DAC, plus the air and the microphone's own latency, which is the same for all. The offset already in
    use is inside `played`, so the result is absolute: the new `offset_ms = max(c) − c` for each receiver (luch-linux
    `offsets_from_heard`), sent with `offset`, not added to the old one.
  - Played only for the sender whose group session is playing here (else `not_playing`), when this receiver plays
    its sound (role `audio` or `both`, else `probe_off`), with the clock synced (else `not_synced`) and the sound
    running and not muted (else `not_playing`). A new probe replaces one still running; an ended session or sound
    that stops gives `not_playing`. `sync.probe` in the welcome: the receiver plays probes.
- **Receiver rules.** The sound plays at `pts + D + offset`: silence or a skip with 3 ms fades beyond 20 ms of error,
  below it single frames dropped or repeated at most 0.1 %; a chunk not there in time is stood in for, for its length,
  as a lost one is (section 4, audio: a fade to silence).
- **Sound format.** A group's sound is one stream, so it goes in a format every member that plays sound plays: the
  first in the first member's `hw.audio` that all the others list too, else that member's first (the others then get
  no `audio`). `audio/pcm` goes to the scheduled playout without a decoder and is played, timed and calibrated (the
  sweeps below) the same as decoded Opus. A
  picture is released at `pts + D + offset − P/2` (P the display period), so the VSYNC at or after lands on it.

## 4l. Waking another TV by Bluetooth

A TV in standby may have no network (XGIMI projectors turn Wi-Fi off): only its remote's power-key advertisement
wakes it, Bluetooth LE manufacturer data under MediaTek's company id `0x0046` (luch-linux `luchd/src/wake.rs`, learned
from the remote). A sender that cannot put that on the air itself (macOS lets an app advertise only a name and service
UUIDs) asks a receiver that is on and in Bluetooth range of the sleeping TV to send it:

```
sender   → {"t":"ble_wake","company":70,"data":"<hex>","ms":2000}
receiver → {"t":"ble_wake","ok":true}     once it has been on the air for ms
           or {"t":"error","code":"no_ble"|"not_allowed"|"busy"|"bad_request","for":"ble_wake","detail":"..."}
```

- The receiver lists `"ble_wake"` in `modes` only when it can send it: an LE advertiser, Bluetooth on and, on Android
  12+, "Nearby devices" (`BLUETOOTH_ADVERTISE`) granted. Like everything after `hello`, it is obeyed only from a
  sender let in (paired, or allowed on the TV).
- `company` must be 70 (`0x0046`): nothing else is relayed. `data`: the bytes after the company id, 2 to 20 in hex
  (with the flags and the service they must fit one legacy advertisement). `ms` is cut to 100–5000; left out, 2000
  (about one press of the remote).
- What goes on the air is luchd's advertisement: connectable, discoverable, service UUID `0x1812` (HID) and the
  data, ten times a second at high power. luchd also sets the keyboard appearance `0x03c1`; Android has no public call
  for an advertisement's appearance, so the receiver's goes without. Its own card (1c) is off the air meanwhile.
- One at a time: another request while one is on the air is `busy`. `not_allowed`: the sender is not let in, or this
  device lacks the Bluetooth permission (never asked for because of a network message: the status screen asks once).
  `no_ble`: no adapter, Bluetooth off, or the advertising failed. An older receiver answers `unknown` (section 3).

## 4m. Direct: Bluetooth LE, then a Wi-Fi Direct group

The last rung, for a sender and a TV with no network between them (a guest Wi-Fi that keeps clients apart, no common
LAN): the request goes over Bluetooth LE, the receiver makes a Wi-Fi Direct group (a soft access point,
`DIRECT-xy-…` with a WPA2 passphrase), and the sender joins it as an ordinary Wi-Fi network (macOS has no Wi-Fi
Direct; Linux could, but a plain client is the same on both). Then everything is plain Luch over that network.

1. **The card.** A receiver that can do it puts its L2CAP PSM in the card (1f) and advertises it connectable.
2. **The channel.** The sender connects over LE to the advertiser and opens an L2CAP connection-oriented channel on
   that PSM (Android `listenUsingInsecureL2capChannel`, API 29+; macOS `CBPeripheral.openL2CAPChannel`; BlueZ an
   L2CAP LE socket). No Bluetooth pairing: the link is not trusted.
3. **On it: the TLS control channel, byte for byte** (sections 3, 3a): TLS with both certificates, the pins, the
   6-round code check, hello and welcome, JSON lines. The hello carries `"via":"ble"` and `"want":["direct"]`. An
   unpaired sender pairs with the code on the TV, and that is the person's yes for its first request on that
   connection; a paired one is asked on the TV every time: "Linux Laptop wants to connect directly (Wi-Fi Direct).
   The TV keeps its own Wi-Fi if it can." Allow / Deny. Over this channel only `hello`, `ping`, `pong`, `bye`,
   `error` and `direct` are taken; anything else is `not_allowed` (nothing is shown over Bluetooth). The receiver
   knows the channel by itself (`via` is for logs): refusal limits count against the Bluetooth device, and a
   receiver that bridges the channel to its own TLS port on loopback gives it no trust of loopback.
4. **The request**, after the welcome:

```
sender   → {"t":"direct"}
receiver → {"t":"direct","ssid":"DIRECT-xy-Luch-abcd","pass":"<8..63 chars>","freq":<MHz or 0>,
            "addr":"192.168.49.1","port":<plain control port>,"tls_port":<TLS port>}     once the group is up
           or {"t":"error","for":"direct","code":"denied"|"no_p2p"|"not_allowed"|"busy"|"timeout","detail":"..."}
```

   `denied`: Deny or Back on the TV, or the same sender (key or Bluetooth device) was denied in the last 10 minutes.
   `no_p2p`: no Wi-Fi Direct, Android before 10, Wi-Fi off, the group could not be made, or the permission is missing
   (the detail says which). `not_allowed`: not over TLS. `busy`: the TV is asking about another sender's request
   or anything else (a pairing, a takeover), or Wi-Fi Direct is busy with something else. `timeout`: nobody answered
   in 60 s, or the group did not come up in 20 s.
   The welcome lists `"direct"` in `modes` only when the receiver can make a group; a request also works over TLS on
   the LAN. An older receiver answers `unknown` (section 3).
5. **The group.** Made on demand with a fresh random name (`DIRECT-xy-Luch-abcd`) and passphrase (16 letters and
   digits) on 5 GHz when the chip can, else on any band; if the system takes no name of ours it makes its own and
   that is handed out as it is. One at a time: a request while one is up gets the same group, after its own Allow. It
   stays while any connection to the receiver over it is open, and 2 minutes after the last one ends (or after it was
   handed out, if nobody came); then it is removed. The TV keeps its own Wi-Fi where the chip can do both.
6. **Then.** The sender keeps the Bluetooth channel only until it has joined; it connects to `addr:tls_port` with
   the same pin, as to any receiver, and everything (mirror, cast, groups, input) is as usual. Afterwards the sender
   goes back to the Wi-Fi it was on. Senders offer it as the last rung of the find ladder, and only after asking:
   it takes the computer off its Wi-Fi.

Android: the L2CAP server needs Android 10 and, on 12+, "Nearby devices" (`BLUETOOTH_CONNECT`); the group needs
"Nearby Wi-Fi devices" (`NEARBY_WIFI_DEVICES`, `neverForLocation`) on 13+, and the location permission on 10–12.
They are asked for once on the status screen, never because of a request. The group's own address is never put in
the card or used for discovery.

## 4n. The TV asks for a computer's screen

The other way round from everything above: the person is at the TV and wants a computer's screen on it ("Show this
computer's screen"), like picking a laptop from the TV's remote. The TV only asks; the sender decides and, on yes,
starts its usual mirror (section 4) over its own control channel. Nothing is ever shown without the sender's person
saying yes, except for a TV they told to be let in always.

1. **Who can be asked.** A sender that takes requests says `ask=<port>` in its `_luchsrc._tcp` TXT (1a): a TLS port,
   any number. The TV lists the senders it sees there; one whose `id` it paired with (section 3a) can be asked, the
   others are listed as needing a pairing first (show something on this TV from that computer once).
2. **The channel.** TCP from the TV to that port, TLS 1.2 or 1.3, both sides with the certificate they pair with (the
   TV's receiver certificate, the sender's own). Each side checks the other's fingerprint against its pin: the TV the
   one it paired under the sender's `id`, the sender the one it pinned for the receiver the request names. No plain
   port: a request is never taken without TLS. The TV binds its socket to the interface the sender was found on
   (section 2); the sender listens on all of its interfaces, IPv4 and IPv6 (luchd: port 47804, else any free one).
   One JSON object per line, as section 3. A first line that is neither `screen_request` nor `report_started` (6d) is answered
   `{"t":"error","code":"unknown","for":"<t>"}` and closed; a TV reads that, as any `error`, as `unavailable`.

```
receiver → {"t":"screen_request","id":"<receiver uuid>","name":"Living room TV","app":"luch-android/0.5.3"}
sender   → {"t":"screen_answer","answer":"asking"}                 the person is asked (only when they are)
sender   → {"t":"screen_answer","answer":"yes"}                    or "yes" with "remembered":true, nobody asked
         or {"t":"screen_answer","answer":"no","reason":R,"retry_s":N,"detail":"..."}
```

   The sender closes after its answer. The TV closing first (Back while waiting) withdraws the request: the
   question goes away on the sender. `R`: `denied`, `never`, `not_paired`, `busy`, `timeout`, `dismissed`,
   `unavailable` (schema `screen_answer`; an unknown reason is shown by its detail). The sender answers
   `not_paired` when the certificate is none it pinned or is pinned under another receiver than the request's
   `id`; it then shows nothing to its person and keeps nothing. The TV checks the sender's certificate before it
   sends anything: against every key it paired with under that sender's `id`. Names are shown as one line of at
   most 200 characters, never as markup. A yes goes out before the mirror starts: a mirror that then fails shows on
   the TV as one that did not come.
3. **The answer, per TV**, a setting on the sender for each paired TV:

| Setting | A request is |
|---|---|
| Yes after the first yes (default) | asked about with Allow, Allow always and Deny; once Allow always was chosen, yes at once (`remembered`) |
| Ask every time | asked about with Allow and Deny |
| Never | `no`, `never`, without asking |

   Allow is a yes this time; Allow always also remembers it for this TV (the setting stays the default, now
   answered); Deny is `denied`. The question waits 60 s (`timeout`); closed without a button it is `dismissed`.
   Allow always is kept with the certificate it was given under: the TV paired again under its id with another key
   is asked again. Forgetting the TV's pairing forgets its setting.
4. **Limits** (on the sender, per TV by its certificate): one question at a time for all TVs (another is `busy`,
   `retry_s` 30); at most 5 questions per TV in 10 minutes (then `busy`, `retry_s` the seconds until fewer than 5
   are left in the window: until the 5th newest is 10 minutes old); after 3 Denies from one TV within an hour, that
   TV gets `denied` without a question, `retry_s` until the 3rd newest Deny is an hour old. A remembered yes and
   `never` are not counted. At most 16 connections at once (4 from one address), each with 5 s for the handshake
   and the request together. A request while this sender already shows its
   screen on that TV is `yes` at once and starts nothing new.
5. **While showing.** A sender that started showing because a TV asked says so where its person sees it (a
   notification or its menu: "Living room TV is showing this screen", with Stop) for as long as it shows.
6. **On the TV.** The list of senders, then "Asking Linux Laptop..." with Cancel; on `asking`, "Waiting for the
   answer on Linux Laptop"; on `yes`, "Linux Laptop is starting" until its mirror comes (20 s, then "Linux Laptop
   did not start"); on `no`, the reason in words (`retry_s` as a time).

Which senders take requests is in `luch-parity` (`spec/screen_request.json`: the answers to every setting, limit
and pairing, the same on every sender).

## 4o. Every paired device sees and controls the show

What the TV shows is not only its sender's business: anyone at home with a paired phone or computer sees in its list
that the TV is showing something, what and from whom, and can pause it, turn to the next one or stop it, as with the
remote. A device that is not paired learns only that the TV is busy, as before, and controls nothing.

```
receiver → welcome.show = {"kind":...,...}                    to a paired sender: what is shown now
receiver → {"t":"show_state","show":{"kind":"media","from":{"id":"<sender id>","name":"Linux Laptop"},
            "title":"Big Buck Bunny","state":"playing","pos":12.5,"dur":596.5,"rate":1.0,"live":false,
            "at":2,"of":12,"can":["play","pause","toggle","seek","skip","next","prev","stop"]}}
sender   → {"t":"media_cmd","do":"play"|"pause"|"toggle"|"seek"|"skip"|"next"|"prev"|"stop","pos":<s>,"by":<s>}
receiver → (nothing: the next show_state says it)  or {"t":"error","code":"not_allowed"|"nothing_shown"|"cannot","for":"media_cmd"}
receiver → {"t":"stop","by":"receiver","reason":"stopped_elsewhere","who":"Phone"}   to the show's sender, when another stopped it
```

- **`show`** (`protocol/schema/common.json`, `show`). `kind`: `none`, `mirror` (a screen), `audio` (sound only, 4d),
  `media` (4b), `photo` (4a), `doc` (4g), `app` (one of the TV's own apps a sender opened, 4f); `busy` only to a
  sender that may not know more. `from`: the `id` and `name`
  of the hello of the sender whose show it is (a sender finds its own by its `id`). `title`: the media's title, the
  `now_playing` title of a mirror or sound (with its artist after ` — `), the document's name, the photo's name, the app's name as the TV lists it (`YouTube`).
  `state`, `pos`, `dur`, `rate`, `live`: as in `media_state` (4b), for media, and from `now_playing` (4d) for a mirror
  or sound when its sender tells them. `at` and `of`: the photo shown and how many, the page shown and how many (from
  0). `can`: what `media_cmd` does on it now, for anyone paired (below). Every field but `kind` may be missing.
- **Who is told what.** A paired sender (TLS, section 3a) gets the whole `show` in its welcome, a probe's too: the
  short query of 4e, which every sender makes when its menu opens, on the TLS port with its pin for a paired TV, so
  the list shows the show with the volume and nothing new is asked. Every paired connection that is let in and lists
  `show` or `control` in its hello's `want` then gets `show_state` whenever anything in it but `pos` changes, and when `pos` jumps (a seek: more than 2 s away from where
  `rate` × the time since would put it); never on a timer: between them a sender moves `pos` on by `rate` while
  `playing`. Only those that ask: an older sender reads the line after its `media` or `start` as the answer, and a
  `show_state` comes just then. The plain port's welcome (an older or unpaired sender) says only `{"kind":"busy"}` or `{"kind":"none"}`,
  and gets no `show_state`.
- **Staying subscribed.** A sender that wants the pushes without showing anything (a phone's notification, a menu
  kept open) says hello on the TLS port with `"want":["control"]`: it is let in as any paired sender, but quietly, as
  one that wants only `logs` or `reports` (6a): no toast, no bench, not listed as connected. It gets the welcome,
  `show_state`, `volume` and `device` (4e), and may send `media_cmd` and `volume`. A sender that only sends one
  command may do the same and say `bye` after it.
- **`can`**, by kind. Media: `play`, `pause`, `toggle`, `stop`, and `seek`, `skip` unless live; `next` and `prev`
  when its `nav` has that episode (4b). A mirror or sound: `stop`, and from its sender's last `now_playing.can`:
  `play_pause` gives `play`, `pause` and `toggle`; `next` gives `next`; `previous` gives `prev`; `seek` gives `skip`.
  Photos: `next` unless the last one is shown, `prev` unless the first, `stop`. A document: the same by page, `stop`.
  An app: `stop`, when the TV may go to its home screen from the background (the Android receiver: before Android 10,
  or with "Display over other apps"; else nothing); the app plays on its own, the TV cannot tell it more.
- **What the TV does.** Media: `play`, `pause`, `toggle`, `seek`, `skip` go to its player, `next` and `prev` to its
  sender as `media_go` (4b); the sender's `media_state` says `"by":"receiver"` for a change another device made. A
  mirror or sound: the command goes to its sender as the `media_key` the remote would send (4d): `toggle`
  `play_pause`, `play`, `pause`, `next`, `prev` `previous`, `skip` `seek_forward` or `seek_back` by the sign of `by`.
  Photos and documents turn to the next or previous one; their sender hears `photo_index` or `doc_page` as after the
  remote. An app: `stop` takes the TV back to its home screen, as the remote's Home would. `stop` ends the show: its sender gets `{"t":"stop","by":"receiver","reason":"stopped_elsewhere","who":"<name>"}`
  (the hello name of whoever stopped it) and tells its person who stopped it, in words; the screen goes back as after
  Back.
- **Who may.** The show's sender, as before, everything of 4b on the connection that started it, and `next`, `prev`
  and `stop` too. Any other sender paired over TLS and let in (the same computer's other connection too): only what is
  in `can`. Refused: a sender on the plain port that is not the show's (`not_allowed`, "only a paired device controls
  another's show"), nothing shown (`nothing_shown`), a `do` not in `can` (`cannot`); these errors go only to a
  connection whose hello asked for `show` or `control`, an older sender hears nothing, as before. Two devices at once: the last
  command wins; everyone hears the result in the next `show_state`, the show's sender in its own messages too.
- **What every sender shows** (luch-parity's `spec/show.json` holds them to it). Next to the TV's name, after its
  levels (4e), one line: `▶ showing <what> from <who>`, or `⏸ paused <what> from <who>` when `state` is `paused`;
  `▶ busy` for `busy`; nothing for `none`, an unknown `kind` or no `show`. `<what>` is the `title` cleaned by the
  text rule of `nav` (4b) and cut to 60 code points with `…` added when cut; without one `screen`, `sound`, `video`,
  `photos`, `document` or `an app` by kind (`▶ showing YouTube from Pixel 8`, `▶ showing an app from this device`); photos and documents add ` <at + 1>/<of>` when both are numbers. `<who>` is `this
  device` when `from.id` is the sender's own id, else `from.name` cleaned the same way, else `another device`. The
  TV's menu then offers, in this order and only what `can` has: Previous (`prev`), Play (when `paused`) or Pause
  (sent as `play` or `pause` when `can` has it, else as `toggle`), Back 10 s and Forward 10 s (`skip` by −10 and 10), Next (`next`), Stop the show (`stop`). The
  volume stays as 4e has it (`volume`, which any let-in sender may set).
- An older receiver sends no `show`: a sender shows nothing and offers no controls for it. A sender may still send
  `media_cmd` for its own show, as before.

## 4p. Moving the show to another TV

From where the show is controlled (the menu row of the TV showing it, a phone's Now Playing, the browser extension's
popup), "Move to ▸ <TV>" hands this sender's own show to another TV in one step: the same video at the same
position, speed and tracks, or the same screen. Nothing new goes on the wire: the move is a `media` (4b) or a `start`
(4) to the new TV and a `stop` to the old one, in this order. luch-parity's `spec/move.json` holds every sender to the
same rule (luch-proto's `handover` for luchd and luch-win). "Move to ▸" is the last entry of the show's controls,
after those of 4o.

- **What moves.** Only a sender's own show (`show.from.id` its own id, or its own cast to a TV without Luch): media
  (a file, a link, a page's video), a mirror, sound only. Photos and documents offer no move. Another device's show
  offers none either: only its sender has the file or the screen (the caller's check: the rule is asked only for
  the sender's own show). Nor does media that has ended or failed.
- **Where to.** Every other TV the sender knows, in the order of its list. A TV is offered when one of its ways takes
  the show: media goes to a Luch receiver whose welcome lists `media` in `modes` (an empty or missing list is not
  known, and taken as able), to Cast, DLNA and AirPlay, not to Miracast or any other way alone; a mirror to a Luch receiver listing
  `mirror` and to the ways this sender mirrors to; sound only to a Luch receiver listing `audio`. Otherwise the TV is
  greyed out with the kind's reason: `does not play videos`, `cannot show this screen`, `cannot play this sound`
  (`Bedroom TV — does not play videos`; the name by the text rule of 4b, 60 code points with `…`, `TV` when nothing
  is left).
- **What the new TV is asked.** From the old TV's last `media_state` (Cast, DLNA and AirPlay: the state the sender
  keeps for them; before any, the `start`, `rate` and `paused` of the `media` it sent, as `pos`, `rate` and
  `loading` or `paused`, with no time gone by), heard `elapsed` ago: `start` the position moved on by `rate` × `elapsed` while `playing` (not while
  `loading` or `paused`), at least 0 and at most `dur`, in seconds rounded to the millisecond; none for a live stream. `rate` kept on Luch
  and Cast, 1 on DLNA and AirPlay. `paused` when it was paused. The same `src`, `headers`, `title`, `poster`, `subs`
  and `nav`; a converted stream (4b) is converted again for the new TV's welcome, its `start` moved on by `rate` ×
  the time the conversion took to open (unless paused; a plain cast's `start` stays as asked).
- **Tracks** follow by what they are, not by id: on the first `media_state` of the new TV that lists a track (an empty list while it loads is none; once:
  later the person's own choice there stays), the sender asks
  (`media_cmd` `audio`, `sub`) for the one of the old track's language (its part before `-` or `_`, without case;
  `und` and an empty tag are no language),
  the one with the same label first, else the first of that language; by label when it had no language; subtitles
  off (`id` null) when they were off and the new TV shows some. Nothing when no track matches or it is selected
  already. Cast takes the same by its track ids; DLNA and AirPlay keep their own.
- **Order.** The new TV first. Once it plays, or holds the video paused (`media_state` `playing` or `paused`; for a
  mirror, its first picture after `start`), the old one gets `stop` and the person reads `Moved to <TV>`. A refusal
  (`error` for the `media` or `start`, `media_state` `error` or `ended`, a `stop` from it, no connection) or 30 s
  without playing stops the new one and leaves the old one as it was: `Could not move to <TV>: <why>. Still on <old
  TV>.` (`<why>` the refusal's `detail` by the text rule, its trailing `.`, `!`, `…` dropped, else `it did not start`
  or `it did not start within 30 s`). A `cannot_decode` is not yet a refusal: the sender sends once more, converted,
  as 4b says, and only that one's failure ends the move. The 30 s count from when the new TV took the request
  (`media_ready`, or the welcome after `start`), so a question on it (pairing, "Who may take the screen" in 4) does
  not run them out. If the old show ended meanwhile, nothing is stopped, and a failure leaves out `Still on`. Other paired devices see the move in their `show_state`s
  (4o): the old TV's goes to `none`, the new one's says this sender.
- **A mirror** is started on the new TV as a second session while the first goes on; once its first picture is
  shown the first session ends. A sender that can hold one session only ends the old one right after the new one's
  `start` is accepted; a failure then says the words without `Still on` (the old show is gone).

## 4q. A phone's camera and microphone for a computer

A phone or tablet with Luch gives its camera, its microphone or both to a paired computer, which offers them to its
own programs as a webcam and a microphone (luchd: PipeWire nodes, luch-linux `docs/camera.md`). The media goes the
other way from everything in section 4: the receiver sends and the sender receives. Everything else is section 4's:
the control connection and its pairing (3, 3a), the packets, the codecs, the sealing. "Computer" below is the sender
of section 3 (the side that said `hello`), "phone" the receiver.

1. **Who offers.** A phone whose welcome has `camera` (schema `welcome`, `$defs/camera`): `v` 1, its `lenses` (each
   an `id`, where it faces: `front`, `back`, `external`, the largest picture `max`, its frame rates `fps`, whether it
   has a `torch`, its largest `zoom`), the video MIME types it encodes (`video`, best first) and the
   formats its microphone is sent in (`audio`). Only over TLS, and only by a device that has a camera or a microphone
   and whose person has not turned "Camera for computers" off; a TV says none. A receiver without `camera` answers
   `camera_start` as any unknown `t` (section 3).
2. **Asking.** On the computer's control connection, over TLS only (the plain port answers `not_allowed`):

```
sender   → {"t":"camera_start","video":{"lens":"back","width":1280,"height":720,"fps":30,
            "codecs":["video/hevc","video/avc"]},           left out: the microphone alone
            "audio":{"codecs":["audio/pcm","audio/opus"]},    left out: the camera alone
            "video_port":P,"audio_port":Q,"crypt":"aes-128-gcm","key":"<base64, 16 bytes>"}
receiver → {"t":"camera_state","state":"asking"}             the phone's person is asked (only when they are)
receiver → {"t":"camera_state","state":"on","video":{"codec":"video/hevc","width":1280,"height":720,"fps":30,
            "lens":"0","facing":"back","torch":false,"zoom":1.0,"rotation":0,"mirrored":false},
            "audio":{"codec":"audio/pcm","rate":48000,"channels":1,"frame_ms":5}}
         or {"t":"camera_state","state":"off","reason":R,"detail":"..."}
sender   → {"t":"camera_set","lens":"front","torch":true,"zoom":2.0,"width":1920,"height":1080,"fps":30}
sender   → {"t":"keyframe"}                                  an IDR is needed (the start, or after a loss)
sender   → {"t":"camera_stop"}                               answered {"t":"camera_state","state":"off","reason":"stopped"}
```

   Who receives the media opens the ports and makes the key, as in section 4: here that is the computer, so both
   come in `camera_start`, a new key with each one. `video.codecs` and `audio.codecs` are what the computer takes,
   best first; the phone sends the first of each it can make and says which in `camera_state`. The size is the picture on its side (`width` the longer); the phone takes the nearest size its
   lens and encoder make, never a larger one, and the rate at most `fps`. `lens` is a lens's `id` or a facing; left
   out, the lens last used for this computer, else the back one.
3. **The media.** UDP from the phone, from the address of its end of the control connection, to the computer's
   address on that connection at `video_port` and `audio_port`; the computer takes it from that address alone. The
   packets are section 4's, byte for byte: the 24-byte header (kind 1 video, 2 audio; `host latency` the phone's
   capture to send; D = 0), frames cut into shards, every frame sealed under `key` (there is no unsealed camera).
   Video: one access unit a frame, no B-frames, an IDR with its parameter sets first and whenever the computer says
   `keyframe` (the computer applies section 4's receiver rules: a lost frame drops everything until an IDR, asked
   for again after 300 ms). Audio: `audio/pcm` (16-bit little-endian, 48000 Hz, frames of 5 ms) or `audio/opus` with
   its OpusHead packets, as section 4 says; a microphone is sent in one channel (`channels` 1: PCM frames of 480
   bytes), which is the one thing a camera's sound may differ in from a mirror's. No redundant copies. `pts` is the
   capture time on one clock for both.
4. **Turning.** The stream's frames are the sensor's, on their side, never turned or mirrored. `rotation` says how
   many degrees clockwise they are to be turned to stand upright as the phone is held now, `mirrored` that the lens
   faces its person. A new `camera_state` `on` comes whenever something in it changes (the phone turned, another
   lens, the torch, the zoom, a new size); the computer turns the picture itself.
5. **Changing.** `camera_set` while `on`: any of `lens` (an id, a facing, or `next`), `torch`, `zoom`, `width` and
   `height` together, `fps`. The stream goes on with the same ports and key and its sequence numbers running on; a
   new lens or size begins with an IDR. What the phone cannot do (a torch the lens has not, a zoom beyond its range)
   stays as it was or is held to the range, and the `camera_state` that answers says what is in use. A later
   `camera_start` on the same connection while `on` (the computer wants the microphone too, or no longer the
   picture) replaces the first: new ports and key, nobody asked again.
6. **The phone's person decides**, per paired computer (by its certificate), a setting on the phone:

| Setting | A `camera_start` is |
|---|---|
| Ask (default) | asked about with Allow, Always allow and Deny; `asking` goes out first |
| Start at once | started, `on` with `"remembered":true`, nobody asked |
| Never | `off`, `never`, without asking |

   Allow is a yes for this connection; Always allow also sets "Start at once" for this computer; Deny is `denied`.
   The question waits 60 s (`timeout`); closed without a button it is `dismissed`. The question is a notification
   (and the screen it opens): a phone asks for the camera's and the microphone's permission there, the first time.
   Forgetting the computer's pairing forgets its setting. `R` is also `busy` (another computer has the camera, or
   another question is up), `no_permission` (Luch may not use the camera or the microphone there), `background`
   (the system did not let Luch open them from the background and nobody tapped its notification: "Android"
   below), `no_camera`, `no_microphone`, `failed` (the camera, the microphone or an encoder failed, `detail`),
   `stopped` (the computer's `camera_stop`) and `stopped_here` (Stop on the phone). An unknown reason is shown by
   its `detail`.
7. **While on.** The phone says so where its person sees it: a notification that stays ("Linux Laptop is using this
   phone's camera", with Stop), besides the system's own camera and microphone indicators. One computer at a time.
   The camera ends with `camera_stop`, with Stop on the phone, when the control connection closes or is silent for
   30 s (section 3), and when the computer's media ports answer nothing: the phone sends no media without a control
   connection that asked for it.
8. **When the computer asks.** A computer should ask only while something there uses the camera or the microphone,
   and stop when nothing does (luchd: while a program has the PipeWire node open, and 5 s after the last one closed
   it), so that a phone standing by a monitor does not run its camera all day.

**Android.** The camera and the microphone are opened by a foreground service of the types `camera` and
`microphone`. Android lets an app start one, and use either, only while the person can see the app or has just
answered its notification (Android 11+ for the use, 14+ for the start): that is how the first yes works on every
version. "Start at once" has no person at the phone, so it needs one of the exemptions Android gives: Luch on the
screen, or the "display over other apps" permission (Android 11 to 14: the permission alone; Android 15+: the
permission and a window of it on the screen, which Luch puts up for the start: a small "camera in use" mark). Without
one the start is refused by the system: the phone then says `asking` and shows a notification whose tap starts it
(no question, the yes is the setting's); with no tap in 60 s, `off` with `background`. The same when Luch has not
been given the camera's or the microphone's permission yet: it is asked for on that screen. Android 9+ gives a camera only to an app with a foreground service or on the screen; Android 5 to 8 have
none of these limits. Opus from the microphone needs Android 10+ (the system's encoder); older ones send PCM.

Schemas: `camera_start`, `camera_state`, `camera_set`; `camera_stop` is `{"t":"camera_stop"}` alone.
## 4r. Phone calls on a computer

A phone that runs Luch tells the computers its person chose about its phone calls, and they answer, decline, hang up
and dial on it, as a Mac does for an iPhone. The phone is the *receiver* here (it holds the TLS port and the list of
paired computers, section 3a) and the computer the *sender*, on a connection of its own that shows nothing. The
call's card and its buttons always go over Luch; its voice goes over Bluetooth hands-free (HFP) where the phone and
the computer are also paired there, and, as an experiment, over Luch itself (below). Off until the phone's person
turns it on, per computer.

```
receiver → welcome.calls = {"v":1,"can":["answer","decline","hangup","dial","mute"],"voice":[],"bt_name":"Pixel 8"}
sender   → hello "want":["calls"]                         subscribes: quiet, as "control" (4o)
receiver → {"t":"calls","calls":[{"id":"7","state":"ringing","dir":"in","number":"+15550100","name":"Alice",
            "line":"SIM 1"}],"muted":false}               at once after the welcome, then on every change
sender   → {"t":"call_cmd","do":"answer"|"decline"|"hangup","id":"7"}
         | {"t":"call_cmd","do":"dial","number":"+15550100"}
         | {"t":"call_cmd","do":"tones","id":"7","tones":"12#"}
         | {"t":"call_cmd","do":"mute","on":true}
receiver → (nothing: the next calls says it)  or {"t":"error","code":C,"for":"call_cmd","detail":"..."}
```

- **Who is told.** Only a sender paired over TLS (never the plain port) that the phone's person switched calls on
  for, by its pinned certificate; the switch is off for every computer until then, and forgetting the pairing
  forgets it. Only such a sender's welcome has `calls`, a probe's too; to anyone else the phone says nothing of
  calls, not even that it could. Nothing is pushed without `calls` in the hello's `want`; such a connection is let in
  quietly (4o, "Staying subscribed") and gets the welcome, `calls` and pings. `call_cmd` from anyone else is
  answered `not_allowed`.
- **`welcome.calls`** (schema `welcome`). `v`: 1. `can`: the `do`s this phone carries out now, with the permissions
  it has (an Android phone never lists `tones`: only the dialer may send them; they go over HFP). `voice`: the ways
  the voice can travel besides the phone's own speaker: `luch` when the experiment below is on and can work; HFP is
  not listed, the computer finds it itself. `bt_name`: the phone's Bluetooth name when it may read it, by which a
  computer finds the phone among its Bluetooth devices.
- **`calls`** (schema `calls`): all of the phone's calls, every time: one that is no longer listed is over.
  `id` names a call for as long as it lasts, never used again on that connection. `state`: `ringing` (incoming, not
  answered), `dialing` (outgoing, not answered yet), `active`, `held`, `ended`. `dir`: `in` or `out`, left out for a call that was already up when the phone began to watch. An `ended` call is listed
  once, with `end`: `missed` (rang and nobody answered), `declined` (declined here or from a computer), `remote` or
  `local` (who hung up, when the phone knows), else `ended`. `number`: as the network gave it; left out when the
  number is withheld or the phone may not read it. `name`: the contact's name when the phone may look it up. `line`:
  the SIM or account in words, on a phone with several. `muted`: the phone's microphone is muted in the call. A phone
  says what it knows: Android's public API does not tell `dialing` from `active` nor `held` from `active`, so an
  Android phone says `active` for both and never `held`.
- **`call_cmd`** (schema `call_cmd`). `answer` and `decline` a `ringing` call; `hangup` any call, all of them
  without `id`; `dial` a `number` (digits, `+`, `*`, `#`, and `,` or `;` for pauses; at most 64); `tones` in a call
  (DTMF: digits, `*`, `#`, `A`–`D`); `mute` with `on`. Refused with `error`, `for` `call_cmd`: `not_allowed` (calls
  are not on for this computer), `no_call` (no such call, or not in that state), `cannot` (a `do` not in `can`),
  `no_permission` (the phone's person took the permission away), `failed` (the phone's telephony refused; `detail`
  says how). Two computers at once: the first answer wins, the other hears `no_call`; both hear the next `calls`.
- **Privacy.** Numbers and names go only inside `calls` and `call_cmd`, on the paired TLS connection, to the
  computers switched on. Neither side writes them to its log, a crash or problem report or any counter: a call is
  logged by its `id`, state and direction, a number as its count of digits. Every implementation has a test that
  its log lines and reports of a call hold no digit of its number and no part of its name.
- **On the computer.** A ringing call is a notification with the name (else the number, else "Unknown caller"), the
  phone's name, Answer and Decline; a missed one a notification that stays. luchd: `dev.luch.Calls1` (docs/calls.md),
  `luchctl call`.

**Three settings, and setting up.** For each paired computer the phone keeps one of three: `voice` (the card, the
buttons, and the voice on the computer over Bluetooth), `notify` (the card only, with Decline: nothing else is in
`can`, and no Bluetooth is touched) and `off` (the default: nothing of calls goes there). `welcome.calls.mode` says
which; a phone with telephony says `{"v":1,"mode":"off","can":[]}` to a paired sender it tells nothing else, so
that the computer can offer the setup. A welcome with `calls` and no `mode` is `voice`. Either end starts the setup
and both walk the same steps: "Take calls on this computer?" (yes: `voice`, then Bluetooth below and its check), else
"Show a notification about calls here?" (yes: `notify`), else `off`.

```
sender   → {"t":"calls_setup","want":"voice"|"notify"|"off"}       on a connection whose hello wants calls
receiver → {"t":"calls_setup","state":"asking"}                    the phone's person is asked (only when they are)
receiver → {"t":"calls_setup","state":"set","mode":M,"calls":{...}}   calls: welcome.calls as it is now
         or {"t":"calls_setup","state":"refused","mode":M,"reason":"denied"|"dismissed"|"timeout"|"busy"|"no_permission"}
receiver → {"t":"calls_setup","id":"<receiver id>","name":"Pixel 8","mode":M}   on the sender's ask port (4n), first line
```

The yes is always the phone's person's: a computer asking for more than it has (`off` → anything, `notify` →
`voice`) is asked about on the phone ("Linux Laptop wants to take this phone's calls", 60 s, the limits of 3a's
prompts), with the permissions the mode needs; asking for less is done at once. The phone also sends `set` by itself
on every calls connection of that computer when its person changes the setting there, and, with no such connection
(the setting was `off`), says so on the computer's ask port as 4n's channel is made (both certificates, pinned): one
line, no answer, the computer then connects with `want:["calls"]`. A connection that wants calls is let in while the
setting is `off` too, for the setup only: it gets no `calls` and may send only `calls_setup`.

**Bluetooth, paired over Luch.** In `voice` the two ends pair their Bluetooth by themselves as far as the systems
let them, over the connection they already trust:

```
sender   → {"t":"calls_bt","do":"pair","addr":"AA:BB:CC:DD:EE:FF","name":"Linux Laptop"}   its adapter, pairable now
receiver → {"t":"calls_bt","do":"pair"}                            the phone asks the computer to begin (it answers with the line above)
receiver → {"t":"calls_bt","state":"asking"|"pairing"}             a permission is asked for; the bond is being made
receiver → {"t":"calls_bt","state":"confirm","passkey":"123456"}   the six digits the phone's pairing shows
either   → {"t":"calls_bt","state":"bonded"}                       this end holds the bond
either   → {"t":"calls_bt","state":"connected","hfp":true}         this end sees the hands-free link up
either   → {"t":"calls_bt","state":"failed","reason":R,"detail":"..."}
sender   → {"t":"calls_bt","do":"check"}                           the phone answers with its state now
```

A phone cannot read its own Bluetooth address, so the computer tells its adapter's and the phone makes the bond to
it; the computer's adapter is pairable for 2 minutes from its `pair`. The phone sends on the passkey its system
shows; the computer confirms the pairing on its side by itself when, and only when, the passkey its Bluetooth asks
about equals the one that came over Luch within those 2 minutes (it waits up to 10 s for the line), then trusts the
device and connects hands-free. What the phone's system still asks its person (its own pairing dialog) cannot be
answered by an app. `R`: `no_bluetooth` (off or absent), `no_permission`, `refused`, `mismatch` (the passkeys
differ: nothing is confirmed), `timeout`, `not_bonded`, `no_hfp` (bonded, but the hands-free link did not come up;
`detail` says what is missing). Both ends say `bonded` and `connected` as they see them, so that each shows the
same result: the voice is counted as working only when both said `connected` with `"hfp":true` and the computer's
own check of its sound path passed. Only in `voice`: else `not_allowed`.

**Voice over Bluetooth (the baseline).** Luch carries no voice here. A computer that is the phone's hands-free
(HFP, the computer in the HF role: PipeWire's `org.pipewire.Telephony`, or oFono) sees the same call there, and
does `answer`, `dial`, `hangup` and `tones` through it, so that the phone sends the voice to the computer as to a
headset; it finds the phone's call there by its state and number, or by `bt_name`. With no such link the commands
go over Luch and the voice stays on the phone: the computer says so ("control only"), it never pretends.

**Voice over Luch (experimental).** Off by default, and only where the phone can take a call's voice at all: an
Android phone needs shell-level access (Shizuku) for `CALL_AUDIO_INTERCEPTION` on Android 13+, and a modem that
supports it. The phone then lists `luch` in `calls.voice`.

```
sender   → {"t":"call_voice","do":"start","id":"7","port":P,
            "audio":{"codec":"audio/opus","rate":48000,"channels":1,"frame_ms":20}}
receiver → {"t":"call_voice","state":"ready","id":"7","port":Q,"crypt":"aes-128-gcm",
            "key":"<base64, 16 bytes>","key_up":"<base64, 16 bytes>",
            "audio":{"codec":"audio/opus","rate":48000,"channels":1,"frame_ms":20}}
         or {"t":"error","code":"voice_unavailable"|"no_call"|"not_allowed"|"codec","for":"call_voice","detail":"..."}
either   → {"t":"call_voice","do":"stop"}        receiver → {"t":"call_voice","state":"stopped","reason":R}
```

Two sound streams of section 4, each as a session's sound is: kind 2, one frame a datagram, the same header, pts,
redundant copies and sealing. *Down*, the far end's voice: from the phone to the computer's UDP port `P`, sealed
with `key`. *Up*, the computer's microphone: from the computer to the phone's port `Q`, sealed with `key_up` (two
keys, as each stream counts its own sequence from 0 and a nonce must not repeat under one key). Each side takes
packets only from the control connection's address. `audio` in `start` is what the computer sends up and would like
down; in `ready`, what the phone sends down: `audio/opus` or `audio/pcm`, mono (`channels` 1), `rate` 48000 for Opus
(the phone resamples the call's 8 or 16 kHz), frames of 10 or 20 ms. A frame goes in one datagram (section 4), so PCM is
16000 Hz in 10 or 20 ms frames or 48000 Hz in 10 ms ones (a 48000 Hz frame of 20 ms is 1920 bytes); the Android
phone carries only `audio/pcm` yet and answers `codec` to an Opus `start`. Both streams are played at once, without the
playout delay of 4k (D = 0): the jitter buffer is the receiver's own, 40 ms at most. The streams end with the call,
with `stop`, or with the control connection; `R`: `call_ended`, `stopped`, `failed`. One computer at a time
(`busy` to another). The same pair of streams is what an intercom between two Luch devices will use; echo
cancelling is each end's own business, on its microphone before it sends (luchd: PipeWire's
`libpipewire-module-echo-cancel` between the microphone and the up stream, with the down stream as its reference).

**Contacts and recent calls.** In `voice` the computer keeps a copy of the phone's contacts and recent calls, as a
car does over Bluetooth's PBAP, so that its "Call" window finds a person at once and without the phone near. Over
Luch:

```
sender   → {"t":"contacts","do":"get","have":"<tag>"}       "have": the tag of the copy it holds, or left out
receiver → {"t":"contacts","state":"list","tag":"T","part":0,"parts":3,
            "contacts":[{"name":"Alice","numbers":[{"n":"+15550100","kind":"mobile"}],"star":true}],
            "recent":[{"number":"+15550100","dir":"in","end":"missed","at":1766070000,"line":"SIM 1"}]}
         | {"t":"contacts","state":"same","tag":"T"}         the copy with that tag is the phone's as it is now
         | {"t":"error","code":"not_allowed"|"no_permission","for":"contacts"}
receiver → {"t":"contacts","state":"changed"}                the book or the recent calls changed: get again
```

- **`tag`** names the book and the recent calls as they are: the same tag, the same content. The list comes in
  `parts` lines (`part` 0 to `parts`−1, each within the 64 KiB of a line); the copy is replaced only when every part of
  one tag came, else the old one stands.
- **`contacts`**: every contact with at least one number, at most 5000. `name` as the phone shows it; `numbers`:
  `n` as stored, `kind` `mobile`, `home`, `work`, `main`, `other`, or the label the person gave; `star`: a
  favourite. **`recent`**: the last 100 calls, newest first: `number` (left out when withheld), `dir` `in` or `out`,
  `end` `missed`, `declined` or `answered`, `at` in Unix seconds, `line` on a phone with several. The name is the
  contact's, which the computer finds itself. Left out (not empty) when the phone may not read its call log:
  `recent` absent keeps the computer's own list of calls it saw.
- **`changed`** is sent at most once a minute, on every calls connection in `voice`.
- **Who.** Only in `voice` and only while the phone's person shares who is calling (else `not_allowed`);
  `no_permission` when the phone may not read its contacts. Android: `READ_CONTACTS` and `READ_CALL_LOG`, asked for
  with "Show who is calling" and explained there; Google Play's build declares neither, and there the copy comes over
  Bluetooth (below). `end` of an `out` call: `answered`, or `missed` when nobody answered.
- **Over Bluetooth instead.** Where the two are paired over Bluetooth, the computer may take the same from the
  phone's PBAP (BlueZ's obexd: `pb` and `cch`), with the phone's own "contacts and call history" question; the copy is
  the same either way. A phone's copy is the newest of the two.
- **On the computer.** The copy is the person's: in a file only they read (luchd:
  `$XDG_DATA_HOME/luch/contacts/<receiver id>.json`, mode 0600), never in a log, crash or problem report (the
  privacy rule above holds for it), and deleted when the phone's pairing is forgotten or its setting leaves `voice`.

## 5. What the receiver can do (`hw`, `bench` in welcome)

`welcome` also carries:

- `hw`: read from the hardware, instant. `video`: per MIME type with a hardware decoder, `decoder`, `max` (WxH),
  `1080p60`, `1080p120`, `2160p30`, `2160p60`, `10bit`, `low_latency` (booleans; one left out is unknown, not
  false), and on desktop receivers `hardware` (false: the decoder runs on the processor). `audio`: the sound formats the
  receiver plays, best first: first the two a session's sound may come in (section 4), then every other MIME type it
  has a decoder for (for cast media, 4b; a session never sends those). `audio_red`: true when it reads redundant
  copies in sound packets (section 4, audio). The Android receiver lists
  `["audio/opus","audio/pcm",...]`: Opus first, a twelfth of PCM's bits over Wi-Fi; `audio/opus` only with a decoder for
  it. Its "Sound format: PCM" setting puts `audio/pcm` first, for a person who wants no codec. A receiver without
  Opus (the iOS app) lists `["audio/pcm"]`. A welcome without the list is from an older receiver: it plays Opus only. `display`: `modes` ("WxH@Hz"), `hdr` (the HDR formats the screen shows: `hdr10`, `hlg`, `hdr10plus`, `dolby_vision`, or Android's number for one not named yet; `[]` for none; an older Mac or Windows receiver's Boolean: `true` reads as `["hdr10"]`, `false` as none), `game_mode` (minimal post-processing / ALLM). `device`: a snapshot
  of `battery`, `charge_mah`, `charging`, `thermal`, `power_save`, `interactive` when available.
  `display` also carries `current` (rotated WxH@Hz), `rotation` (degrees), `refresh` (Hz), `type` (tv/tablet/phone, or desktop for a computer)
  and `density` (pixels per Android dp at `current`, 2.4375 on a phone drawing at 1080x2404): a sender that draws a
  desktop for a phone or tablet makes it that many times smaller in points, the size of the phone's own apps.
  `output` (WxH@Hz, turned like `current`) is the mode the screen really runs at. Many TVs draw their menus at
  1920x1080 and scale them up to a 3840x2160 panel: `current` is then `1920x1080@60` and `output` `3840x2160@60`.
  The picture is a video plane, not the menus, so it is shown at every pixel of `output`. Only the Android receiver
  sends it (Android 6+); the iOS, Mac and Windows receivers, luch-recv and the web receivers do not, and a welcome
  without it is read as `output` equal to `current`. Every sender (luchd, luch-win, the Mac app) aims at it by one
  rule, and parity's `spec/screen.json` holds them to it:

  1. Sizes and modes (`current`, `output`, a decoder's `max`) are `WxH` or `WxH@Hz`, the rate optional and not
     read, `x` or `X` between, both sides whole numbers above 0; anything else counts as not said. Without a
     `current` that reads, `output` is not taken.
  2. Sides are compared long side first, so a phone's mode in its natural orientation still matches.
  3. The same shape within a percent: |oL·cS − oS·cL| · 100 ≤ oL·cS (o: output, c: current, L/S: long and short
     side). Another shape would put bars into the picture.
  4. Fitted, its shape kept and never enlarged, into 3840x2160 and into the sender's own screen in pixels (never
     more pixels than the sender has: a bigger picture would be scaled up there and down here), even sides. The
     `2160p` flags vouch for 3840x2160 only, so a 5K or 8K panel gets UHD in its own shape. Integer arithmetic: when
     it does not fit the box B, it becomes (BL, oS·BL/oL) if oL·BS ≥ oS·BL, else (oL·BS/oS, BS).
  5. Taken only when that is bigger than `current` on both sides, at no more than 60 frames a second, and when
     `hw.video[codec]` (the codec the picture goes in) says its decoder takes it: its `max` (either way round) holds
     it, and

     | size (long x short)         | over 30 fps    | up to 30 fps   |
     |-----------------------------|----------------|----------------|
     | more pixels than 1920x1088  | `2160p60` true | `2160p30` true |
     | up to 1920x1088             | `1080p60` true | `max` alone    |

     No entry for the codec, or one without `max`, takes nothing.
  6. Taken, it stands as `current` stands (upright when `current` is); else `current` is the size, as before.

  The size belongs to the codec: when an encoder refuses and the sender steps to another codec, the size is found
  again for that codec. H.264 encoded on the processor (the last resort) is never raised, and at most 1920x1080 in
  its shape. A frame rate lowered because the TV runs hot never raises the size: the size is judged at the rate the
  person chose. An extended desktop or virtual screen (the sender's own screen at the receiver's size) stays at
  `current`: 4K at scale 1 would make its text tiny. `type` is not read: a phone whose person lowered its
  resolution draws below its panel too, and its decoder's flags still have to vouch for the size.

- `hw.play`: what cast media (4b) plays here, the criteria a sender picks a source by. Read once from the decoders,
  hardware ones first, and taken back where a playback here dropped too many frames:

  ```
  "play":{"v":1,"video":{
    "video/x-vnd.on2.vp9":{"decoder":"OMX.hisi.video.decoder.vp9","hw":true,"max":"1920x1080","max_fps":60,
                           "fps":{"2160":0,"1440":0,"1080":60,"720":60,"480":60},"by":"declared",
                           "profiles":["0"],"10bit":false,"hdr":[],
                           "fallback":{"decoder":"c2.android.vp9.decoder","hw":false,"max":"1920x1080","max_fps":60,
                                       "fps":{"2160":0,"1440":0,"1080":60,"720":60,"480":60}}},
    "video/hevc":{...,"lowered":{"2160":60}}, ...}}
  ```

  Per MIME type of `video/avc`, `video/hevc`, `video/x-vnd.on2.vp9`, `video/av01`, `video/x-vnd.on2.vp8` that has a
  decoder at all (one missing: no decoder for it). `fps`: per size by its short side (3840x2160, 2560x1440,
  1920x1080, 1280x720, 854x480), the highest of 60, 50, 30, 25, 24 the decoder plays it at, 0 for none; `max` and
  `max_fps` are the largest size it plays and its rate. `by` says where that rate came from: `points` (the
  decoder's performance points, Android 10+), `measured` (its measured rates for the size), or `declared` (its
  size and rate limits, which are often more than it can do). `decoder`, `hw`: the hardware decoder that does the
  most (a software one when there is none); `fallback`: the best software decoder when the first is hardware (the
  player tries it when the hardware one cannot). `profiles` (`baseline`, `main`, `high`, `high10` for H.264;
  `main`, `main10` for HEVC and AV1; `0`..`3` for VP9), `10bit` and `hdr` (`hdr10`, `hdr10plus`: the HDR profiles
  the decoder takes; the picture is HDR only where `display.hdr` lists it too) are the first decoder's. `lowered`:
  sizes whose rate a playback here took back (it dropped a tenth of its frames), with the rate declared before;
  a minute played smoothly at or above it gives it back. A rate not given is taken as 30. A sender with several
  sources sends the ones that fit, or all of them with their `codec`, `w`, `h` and `fps` and lets the receiver pick.

  `audio`: per sound MIME type (Media3's names: `audio/mp4a-latm` AAC, `audio/ac3`, `audio/eac3`, `audio/vnd.dts`,
  `audio/vnd.dts.hd`, `audio/true-hd`, `audio/mpeg`, `audio/opus`, `audio/vorbis`, `audio/flac`, `audio/alac`,
  `audio/raw`), how cast media's sound in it plays: `by` is `decoder` (the system's), `ext` (the receiver's own,
  FFmpeg in the builds that carry it) or `passthrough` (as it is, to the TV's or an amplifier's sound over HDMI). A
  type missing from the map does not play here, and a sender converts that sound (4b, "What the TV cannot play").
  Without `audio` (an older receiver), a sender takes `hw.audio`'s list.

  ```
  "play":{"v":1,"video":{...},"audio":{"audio/mp4a-latm":{"by":"decoder"},"audio/ac3":{"by":"passthrough"},
          "audio/vnd.dts":{"by":"ext"}}}
  ```

- `bench`: measured, and left out until done (receivers before 0.7 sent `null`: read it as left out). Per video MIME type `{ms, p95, frames, decoder}` (or `{error}`), with
  `res` (the size measured at) and on Android `key` (the firmware and app version it holds for): decode
  latency at 1920x1080, 60 fps, low-latency configuration, queueInputBuffer → output. `prefer`: the MIME type to
  encode for: the fastest measured decoder, with codecs within 0.5 ms of the fastest treated as tied, and AV1
  within 2 ms (the same picture in fewer bits is time saved on the network, and AV1 is wanted wherever both ends
  have it in hardware; a decoder further behind, like an MStar projector's at 15 ms to HEVC's 9.3, loses).
  Ties favour compression efficiency: AV1, HEVC, VP9, then H.264. This is decode latency only; the sender
  must account for its own encode latency and available encoders before choosing the stream codec.

The device fields are event-driven: the receiver caches them from system callbacks (a sticky battery
broadcast, screen on/off, power-save and thermal listeners) and repeats them in `stats` **only when they
change**. A sender must keep the last value it saw and must not assume the fields are present.

`battery` (percent) and `charge_mah` (milliamp-hours, when the device exposes a charge counter) are sent
with a hysteresis: only when the counter moved by 100 mAh (or 3 percentage points if there is no counter).
A device without a battery (Android's `EXTRA_PRESENT` false: most TVs on mains power, which still report a level)
sends no `battery` at all. `charging` means on power: plugged in whatever the battery's status says (full, "not
charging"), or no battery. A sender counts the device on battery only with `battery` present and `charging` false.
`charging` is sent immediately when the cable goes in or out, and `thermal`, `power_save` and `interactive`
on every change, all in the same `stats` line that already flows once a second.
`thermal_headroom` in `stats` (and `headroom` in `hw.device`) is optional and cached for ten seconds:
0 means low thermal load, 1 means the severe throttling threshold, and values can exceed 1: higher is hotter.
The device counts as hot at 0.7 or higher, or at a thermal status of moderate or worse; senders use the same rule.

**Watching the device is opt-in.** The receiver reports the fields above to every sender (reporting costs nothing),
but shows its heat badge (🔥 in a corner over the picture) only in a session whose `start` carried
`"watch_device":true`. Missing or false means no badge, which is what older senders get. Senders keep it off unless
their person turns on "Watch the TV's heat", and with it off say nothing about the TV's heat, nor warn
about its battery, in their menus and status lines (numbers in a details view or a command's raw stats are fine; the
battery's level next to the TV's name is shown whenever it is below 100%, section 4e).

The receiver measures by itself after install, an app update or a firmware update, and at a sender's first hello
when there is no result yet, but only while nothing plays (a video would lose its decoder); then it sends
`{"t":"bench_result", ...same fields...}` to every connected sender. `{"t":"bench"}` measures now (answered with
`bench_result`, or `{"t":"error","code":"busy","for":"bench"}` during a session).

- `image_types`: the picture formats `photo` shows here, each checked with a sample (section 4a).
- `sub_types`: the picture subtitle formats `media`'s `subs` shows here (`application/pgs`, `application/vobsub`,
  `application/dvbsubs`), each sent as a Matroska file of that one track (section 4b); left out where it shows none.
- `sdk`: the Android API level (21 = Android 5.0 ... 34 = Android 14).
- `limits`: `{"audio_latency_ms":N, "limits":[...]}`, what works worse here than on Android 8.0+, for the sender to
  show and to pick modes by. `audio_latency_ms` here is how long the sound will trail the picture (about 20 on Android 7+), what
  `audio_after_video_ms` in stats measures; not the stats' `audio_latency_ms` (arrival to ear).
  Limits: `audio_lag` (Android 5 and 6: the audio buffer cannot be cut; offer no sound, lagging sound or `sync`),
  `decoder_low_latency` and `game_mode` (before Android 11: no low-latency decoder flag, no minimal post-processing
  request to the display), `wifi_low_latency` (before Android 10), `hdr_info` (before 7: HDR support unknown),
  `display_modes` (Android 5: only the current display mode is listed). Unknown limits are to be shown as is.

Senders send their sound in the first format of `hw.audio` that they can send (`audio/opus`, `audio/pcm`); with no
list, `audio/opus`; when they can send neither, no sound. A sender may let its person choose (the Android app's
"Sound format: Auto / Opus / PCM"): a chosen format is sent when the receiver lists it, else Auto's. For a group see
4k.

Senders: encode `bench.prefer` when they can, in hardware for AV1 (a software AV1 encoder is too slow for a screen);
else the first of AV1, HEVC, H.264 that is in `decoders` and that they can encode; else `video/avc`. With no
`bench` yet the same order applies, so two ends with AV1 in hardware use it. On Android 5 the AVC decoder may only
take the Baseline profile (emulators do; real TVs usually decode High in hardware): the bench then reports an
error for `video/avc` and prefers another codec.

## 6. Crash and error reports

The receiver keeps reports of its crashes and of failures the person will have noticed (no decoder, a decoder that
keeps failing, the picture or the sound stopping on an error): at most 10, a repeat of the same failure only counting
up. It hands them only to a sender that asks with `"reports"` in the `want` of its hello, right after the welcome; an
older sender never sees them. The receiver forgets a report once the sender says it has it.

```
receiver → {"t":"reports","items":[{
              "id":"<uuid>", "kind":"crash"|"error", "time":<ms since 1970>, "last_time":<ms, on repeats>, "count":N,
              "what":"<exception or failure>", "thread":"luch-video", "stack":"<Java stack trace, at most 8 KB>",
              "details":{"codec":"video/hevc","width":1920,"height":1080,"fps":60,"decoder":"..","audio":true,
                         "frames_in":N,"rendered":N,"lost":N},
              "app":"0.2", "android":"14", "sdk":34, "device":"<manufacturer> <model>", "hardware":"<board>",
              "signature":"<what tells two failures apart>",
              "play":{"criteria":"H.264 2160p30 hw; HEVC 2160p60 hw 10bit hdr10; VP9 1080p60 hw, 1080p60 sw; ...",
                      "hw_play":{...hw.play...},
                      "last":{"decoder":"..","hw":true,"codec":"video/hevc","size":"3840x2160","fps":30,
                              "init_ms":45,"rendered":N,"dropped":N,"drop_pct":0.4,"played_s":N,
                              "outcome":"none"|"drops"|"smooth"},
                      "cannot_decode":{"VP9 2160p":2}}}]}
sender   → {"t":"reports_taken","ids":["<uuid>",...]}
```

`play` (optional, once the receiver has read its decoders): its criteria (`hw.play`, section 5, and as one line),
the last cast media playback as it really went (`last`: the decoder the player took, the format, how long the
decoder took to start, frames shown and dropped while playing, and whether that lowered or raised the criteria),
and how often each format was beyond the decoders (`cannot_decode`). A format beyond the decoders (4b,
`"why":"cannot_decode"`) is not a report: the receiver only counts it.

A report holds no logs, no addresses (IPv4 and IPv6 in messages and stack traces become `<ip>`), no device name
given by the person and no sender names. The sender decides what to do with it: luchd shows it to its user and offers
to file it as an issue. Sending reports to a server must stay opt-in on the sender's side. The log is not part of a
report: it comes only when a person asks for it on the sender (6a).

## 6a. Logs

Each device keeps a log of its own: Luch's lines only, never the system's, in at most 2 × 1 MB (Android:
`luch.log` and `luch.log.1` in the app's files; a line is `2026-01-31 20:15:02.123+0100 I <thread>: <text>`). It
holds what explains a problem: each session's start (the sender's `app`, codec, size, fps, then the decoder and the
low-latency keys it took), the stats every 5 s, decoder resets and errors, audio resyncs and underruns, pairing
outcomes. The receiver lists `"logs"` in `modes` (welcome) and hands its log to a sender that asks:

```
sender   → {"t":"logs","max_kb":1024}                  the last max_kb of the log (default 1024, at most 2048)
receiver → {"t":"logs","part":i,"parts":n,"gz":"<base64>"}     part counts from 0: i = 0..n-1, n ≥ 1, in order
        or {"t":"error","code":"not_allowed","for":"logs"}
```

The gzip of the log's text (whole lines, oldest first) is cut into slices of 36 KiB, so each `gz` is at most 48 KiB of
base64 and every line fits the 64 KiB limit; the sender decodes each `gz`, joins the bytes in `part` order and gunzips.
An empty log is one part. Only a sender that is let in gets it, the same rule as for a session: paired over TLS, or
allowed on the TV for this connection (section 3a); not over Bluetooth. Nothing shows on the TV: a sender making a
report says `"want":["logs","reports"]` in its hello, and a connection that wants nothing else gets no "connected"
toast and is not listed as connected (only an unpaired sender still goes through the pairing, so a report asks only
receivers it has paired with).

Unlike a crash report (6) the log has addresses and names in it, and is not scrubbed: the sender must see which
address and which name a line is about to make one report out of several devices, and it hides them all in one
pass, stable across the files, when the person ticks "Hide addresses and names" (on by default). That is safe
because nothing asks for a log by itself: a sender asks only when a person makes a report on it ("Report a
Problem…", `luchctl report`), and the file it writes goes nowhere until that person sends it. The receiver gives the
log only to a sender it already lets show its screen, which can see far more than the log says. A phone or a TV can
make the same file itself: its status screen's "Report a problem" shares its own log, `about.txt` and kept crash
reports through the share sheet (or saves it in Download/). A phone showing its screen on a receiver asks that one for
its log with `{"t":"logs"}` over the same session's connection, already let in; it opens no new connection for a
report, as that would be asked about on the TV.

## 6b. Problem reports: the files that go with one

A report the person sends to the developers ("Send", on any device) is one GlitchTip event (Sentry's envelope, a
new event id for each send: GlitchTip keeps the first event of an id and drops a second). GlitchTip throws Sentry
`attachment` items away, so the report's files (a voice recording, a logs zip, a phone's video or screenshots) go
another way, the same on every device:

- **The report's id**: 32 lowercase hex digits, made when the report form opens; the person's number is `LUCH-` and
  its first 8 digits, upper case. Every event of that report (a send again, a computer joining it, 6d) carries it in
  the `report` tag.
- **Small files go in the event.** The files are taken in their order; each one goes into the event while those in
  it so far stay within **280 KiB (286 720 bytes) before base64**: base64 in `extra` under `file:<name>`, listed in
  `extra.attachments` (`name`, `mime`, `bytes`, `title`, `key`). `tools/report_files.py` writes them out again.
- **The others go to luch-files after the event**, the developers' upload service next to GlitchTip:
  `PUT <scheme>://<the DSN's host[:port]>/luch-files/<event id>/<name>` with `Content-Length` and the file's bytes as
  they are (`luch-files/README.md`, "Client contract"). The event lists them before they go, in `extra.uploads`:
  `{"name","mime","bytes","title","url"}`, and the tag `uploads` says how many. Each at most 200 MiB, at most 12 of
  them and 400 MiB per event; a file beyond that is left out and the person told which.
- **Names**: `[A-Za-z0-9._-]`, 1 to 80, not starting with a dot: any other character (code point) becomes `-`,
  leading dots are dropped (nothing left: `file`), a longer name keeps its last 80 characters (leading dots dropped
  again), a name already taken in the event gets `-2`, `-3`... before its extension (from its last dot). The same
  name in `extra.attachments` and `extra.uploads`. The tables for all of this are luch-parity's
  `spec/report_files.json`.
- **Asked first**: before each file over 1 MiB the sender asks luch-files `OPTIONS <same address>?size=<bytes>`
  (no body): any `2xx` means send it now; `405` or `501` (a service or proxy without it): send, and ask no more in
  this report; any other answer is taken as that file's answer below, as if the PUT had got it. After the PUT's own
  `429` or `503` its retry is the PUT again, with no question (each costs a request of the rate). Files of 1 MiB or
  less are never asked about. A refusal comes before luch-files reads a body, but a sender already
  writing a big one often cannot read it and sees a network error instead.
- **Retries**, per file: a network error, `400 incomplete`, `429` and `503` are sent again up to 4 times, after
  `Retry-After` (at most 60 s) or else 2, 4, 8 and 16 s; `403 event_unknown` (GlitchTip's queue has not taken the
  event yet) up to 4 times after 5, 10, 20 and 40 s; `409 exists` with the file's own `sha256` is done. Anything else
  fails that file; `event_unknown` after its retries, `event_expired`, `event_too_large`, `too_many_files` and
  `storage_full` leave the files after it out too. The report counts as sent once the event is in; the person is
  told which files did not go.

## 6c. Adding to a TV's report from a phone

A TV's report form shows a QR code (and its link) while it is open: `http://<the TV's LAN address>:<port>/r/<token>/`,
a small page served by the TV itself, on its local network only. On it the person writes, records their voice (the
browser's recorder where it has one, else the phone's own recorder app through a file input) and adds photos and
videos from the phone's gallery. What the page sends goes to the TV and joins the form there, as if added on the TV;
the TV sends it with the report (6b), so the page never needs anything of the developers'.

- The token is 128 random bits (base64url), made for that form and no other: it serves the page, takes text and
  files for that report, and nothing else. It dies when the form closes or the report is sent; a request with any
  other path or token is `404`, from an address that is not on the local network `403`.
- `GET /r/<token>/` the page; `POST /r/<token>/text` (UTF-8, at most 16 KiB) adds to "what went wrong";
  `PUT /r/<token>/file?name=<name>` with `Content-Length` adds a file (6b's limits: 200 MiB each, 12 and 400 MiB
  together; the TV keeps it in its cache until the form closes). `201` on success, else `400`, `411`, `413`, `415`
  (types: as luch-files takes) or `507` (no room on the TV) with `{"error":...}`.
- No other server is opened for it and nothing is listening once the form is gone.

## 6d. Computers joining a TV's report

When the person opens the report form on a TV, the TV tells the computers it has paired with that take requests
(`ask=` in their `_luchsrc._tcp`, 4n) and are on its network now, so the person can add to the report from there
("The TV Living room TV is reporting a problem: describe it here"). Over the 4n channel (TLS, both certificates
checked as there), the first and only line:

```
receiver → {"t":"report_started","id":"<receiver uuid>","name":"Living room TV","report":"<report id>","app":"luch-android/0.6.3"}
```

A sender whose ask port takes nothing else says `asks=report` in its TXT (1a): the TV lists it for no
screen request. The sender answers nothing and closes. It takes it only from a receiver whose certificate it pinned under that `id`
(else it closes, shows nothing and keeps nothing), once per report id, at most 5 per TV in 10 minutes, and shows a
notification that opens a small form: what went wrong (text) and files to attach. Nothing leaves the computer
without the person sending that form. Sent, it is the computer's own event (6b: its own event id, its own logs and
the files attached) with the TV's report id in the `report` tag, so the developers see both under one number
(`LUCH-` and the report id's start). The computer's event is its own because the TV's event does not exist until the
person sends there and a second event of one id is dropped; luch-files takes files for an event once it is in.
Which senders join is in `luch-parity` (`spec/report_started.json`).

## 7. Later versions (reserved)

Reed-Solomon FEC shards (the header already has room; parity shards are made over the sealed frame); pairing with a
code shown on the TV (done, section 3a); `media` (done, section 4b); `{"t":"photo",...}` (done, section 4a: a
sender-served link, no inline data); `{"t":"key","code":...}` from the TV remote back to the sender (next slide,
pause); sender-served links over HTTPS with the paired certificates; the mirrored screen's cursor drawn by the
receiver from capture metadata (`pointer` with `"style":"cursor"` and the cursor's image, luch-linux
`docs/presenting.md`); input from the receiver's keyboards, mice, gamepads and touch screen is section 4i.

## 8. Design: who may use a receiver, and why so

**Threats.** A LAN is not a trusted place: a café or hotel Wi-Fi, a flat with guests, a neighbour's laptop on a
shared mesh. Before v1, anyone there could connect to a receiver and show anything, set the volume, open apps and
put it to sleep; anyone who opened luchd's web receiver saw the laptop's screen after one press. Wanted: nothing
reaches the screen without its person saying yes once; afterwards nothing to do; no prompt spam; no extra latency.

**How others do it.**

- *Moonlight / Sunshine (GameStream).* Moonlight shows a 4-digit PIN; the person types it into the host (Sunshine's
  web page). The client sends a salt and its certificate; both derive an AES key from `SHA-256(salt | PIN)` and trade
  encrypted challenges signed with their certificates; then each pins the other's certificate and later sessions
  use HTTPS with client certificates and no PIN. The control stream (ENet) is AES-GCM with a per-session key given
  over HTTPS at launch, audio AES-CBC; video encryption is optional (Sunshine: off on the LAN by default, on for
  WAN), as encrypting it per packet costs weak clients. Weak point: someone in the middle who sees the exchange can
  try all 10^4 PINs offline against it.
- *Android TV Remote v2 (Polo).* TLS with a self-signed certificate on each side; the TV shows a 6-hex-digit code;
  the client proves it by a hash over both certificates' keys and the code (the first byte doubles as a check). Both
  then pin. The same offline weakness: one hash, 16 secret bits.
- *AirPlay.* "Allow access: everyone / same network / home members / password", plus a 4-digit code on the screen
  for a new device. Pairing is SRP-6a (a PAKE, as in HomeKit): a man in the middle gets one online guess, nothing to
  try offline; then Ed25519 long-term keys, verified on every connection (pair-verify).
- *Chromecast.* No pairing on a network: anyone on the LAN can cast; only the receiver is authenticated (a device
  certificate from Google). Abuse is known (casting to TVs on campus and hotel networks); guest mode with a PIN was
  removed. *Miracast.* Wi-Fi Direct with WPS push-button or PIN; TVs show "Allow / Deny / Always", keep allowed and
  blocked lists, and some just accept anyone (the neighbour-casts-to-your-TV complaints).

**What Luch takes.** TLS with self-signed certificates pinned on both sides (Moonlight, Polo, AirPlay's long-term
keys); a code shown on the TV and typed on the sender (all of them); a prompt that does not interrupt what plays and
a code only after Allow when something does (Miracast's question, without its full-screen dialog); refusal limits
and a global pace of prompts (what Chromecast lacks). The code check avoids the offline weakness of Moonlight and
Polo without a PAKE, which would need elliptic-curve arithmetic by hand in a receiver without libraries: the digits
are committed to and opened one at a time, the sender first, as Bluetooth's passkey entry does with bits, so a man
in the middle must guess digits online, once per code shown, under the refusal limits.

**Media.** The UDP stream keeps its latency: no per-packet crypto and no jitter buffer added. A frame is sealed as a
whole (one AES-GCM call over ~30 KB for 1080p, up to ~200 KB for an IDR) and opened when its last shard is in, which
is when it would be decoded anyway. Measured on emulators of an ARM Mac: Android 14, 82 µs to open a 30 KB frame
and 132 µs for 200 KB; Android 6.0, 12 µs and 65 µs; Android 5.0 (an older, slower Conscrypt), 0.46 ms and 3.0 ms. A frame is ~16 ms at 60 fps, and
an IDR comes only at the start and after a loss; a real TV's numbers are the ones that count (the on-device test
`openingAFrameIsCheap` logs them). ring on the sender seals faster still. Unlike Sunshine's default this also covers the LAN:
here the LAN is the place the stream must be safe in, and per-frame sealing makes it cheap. Media is taken only
from the control connection's address (a stranger's packets are dropped before any work), and a forged frame
costs one lost frame at most.

**Direct (4m).** Bluetooth only carries the same TLS channel, so pairing, pins and the code check are what keep a
stranger out, not the radio: the L2CAP link is unpaired and trusted for nothing, and the receiver counts refusals
against the Bluetooth device as it does against an address. The group's passphrase is fresh for each group and
goes only over that TLS channel to a sender let in; even a paired sender's request is allowed on the TV each time,
as it changes the TV's radio; the group goes 2 minutes after its last connection. Whoever joins the group still
meets the TLS port, so the passphrase alone gets nobody onto the screen.

**A TV asking (4n).** The request travels the paired TLS channel only, the other way round, so a TV the sender
never paired with cannot get past `not_paired`, and an unknown TV shows its person nothing (no prompt to spam).
A paired TV can only ask: the yes is the sender's person's, or their own earlier "Allow always" for that one TV,
under the same limits as the TV's own prompts (one question at a time, a pace per TV, a ban after Denies).

**What is not covered yet.** Files, covers and relayed media that a receiver fetches from a sender (sections 4a,
4b, 4d, 4g) are plain HTTP on the LAN, protected by a random token in the path and by being served only to the
receiver's address. The receiver's own announcement is not authenticated (mDNS), so a first pairing trusts the
person to pair with the TV whose code they see.
