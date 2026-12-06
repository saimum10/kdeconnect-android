# Audio streaming extensions

Custom KDE Connect protocol extensions. Stock KDE Connect ignores these packet types.
Both use the normal KDE Connect payload socket (TLS, ports 1739-1764) with an
endless payload (`payloadSize = -1`) of raw PCM (signed 16 bit little endian) or Opus, see
[Codecs](#codecs-pcm-or-opus). PCM is the default.

## On/off switches

Speaker and microphone are two independent switches. Both are **off by default, every time the
device connects**: nothing streams and no virtual device exists while a switch is off.

| | Computer (GSConnect) | Device (Android) |
|---|---|---|
| Speaker | menu: *Play Audio on Phone* / *Stop Audio on Phone* | device page: switch *Play PC audio here* |
| Microphone | menu: *Use Phone Microphone* / *Stop Phone Microphone* | device page: switch *Use as PC microphone* |

The *Audio stream* and *Phone microphone* plugins themselves are switched on and off in the app's
**Advanced audio settings** (3-dot menu of the main page and of a device page), for all devices at
once; they are not in the plugin list of each device. They look like the rows of that list: name
and description, a switch on the right, and while it is on a tap on the text opens the settings
of the plugin.

Either side can switch a feature on or off and the other side follows, so both always show the
real state. A switch turns itself off when its stream ends or the device disconnects. If a request
is not answered (15 s on the device, 20 s on the computer) the switch goes back off.

## Codecs (PCM or Opus)

Speaker and microphone each have a `codec` setting: `pcm` (default, uncompressed, about 1.5 Mbit/s
for the stereo speaker stream) or `opus` (compressed, 96 kbit/s for the speaker and 32 kbit/s for
the microphone). They are independent, eg. Opus for the speaker and PCM for the microphone.

* Computer: device preferences under *Sharing*, *Phone speaker codec* and *Phone microphone codec*
  (settings `codec` of the AudioStream and MicStream plugins).
* Device: *Speaker codec* and *Microphone codec* in the app's **Advanced audio settings** (3-dot
  menu of the main page). Unlike the plugin settings they replace, they are the same for all
  paired devices; a codec chosen earlier in a plugin setting is taken over once.
* **Both sides keep the setting equal**: change it on one and the other follows, the same as with
  the on/off switches. The computer asks for the device's value when it connects, so the value on
  the device wins then. A change made while the device is not connected is replaced by the
  device's value the next time it connects.
* The sender encodes, the receiver decodes by the `encoding` field of the stream packet, so a
  stream always plays, whatever the receiver's own setting is. A change applies to the next
  stream, not to one that is running.

| Direction | Type | Body |
|---|---|---|
| computer <-> device | `kdeconnect.audiostream.codec` | `codec` (`pcm` or `opus`) sets the speaker codec on the other side; `request: true` asks for it |
| computer <-> device | `kdeconnect.micstream.codec` | the same for the microphone codec |

**Opus on the wire**: `encoding` is `opus`, `sampleRate` is always 48000. There is no container.
It is the framing of RFC 4571: every 20 ms Opus packet is an RTP packet (version 2, payload type
96, 48000 Hz clock, no extensions) preceded by its length as a 16 bit big endian number.

* Computer: GStreamer (`gst-launch-1.0`) does the encoding and decoding. For the speaker,
  `parec` -> `gst-launch-1.0` (`opusenc`, `rtpopuspay`, `rtpstreampay`) -> device. For the
  microphone, device -> `gst-launch-1.0` (`rtpstreamdepay`, `rtpopusdepay`, `opusdec`) -> the
  virtual microphone. Nothing else changes, the audio server still gets raw PCM.
* Device: Android's `MediaCodec`, so no extra library. Decoding (speaker) works on every supported
  Android version. Encoding (microphone) is only there from Android 10. Echo cancellation happens
  before encoding.
* If a side cannot do Opus the stream is PCM and the user is told, the setting is not changed:
  * computer without GStreamer (or without the opus/rtp plugins) and Opus chosen for the
    speaker: the speaker stream is PCM, with a notification;
  * Android 9 or older, or a device without an Opus encoder, and Opus chosen for the microphone:
    the microphone stream is PCM;
  * computer without GStreamer receiving an Opus microphone stream: the stream is refused, the
    device is told to stop, and a notification asks to install GStreamer or to choose PCM.

## Computer audio -> device speaker (`audiostream`)

| Direction | Type | Body | Payload |
|---|---|---|---|
| computer -> device | `kdeconnect.audiostream` | `sampleRate` (48000), `channels` (2), `encoding` (`pcm_s16le` or `opus`) | PCM or Opus stream |
| computer -> device | `kdeconnect.audiostream` | `stop: true` | none |
| device -> computer | `kdeconnect.audiostream.request` | `start: true` | none |
| device -> computer | `kdeconnect.audiostream.request` | `stop: true` | none |

Computer (GSConnect): when the speaker is switched on it creates a virtual output
"<device> Speaker" (`module-null-sink`), makes it the default output (playing streams are moved
over) and captures its monitor with `parec`. Switching off restores the previous output and removes
the virtual output. Both can be turned off with the `virtual-sink` and `switch-output` plugin
settings, in which case the monitor of the default output (`@DEFAULT_MONITOR@`) is streamed instead.
Device (Android): `AudioTrack` playback (`PERFORMANCE_MODE_LOW_LATENCY` on Android 8+, unless
"Reduce delay" is on) with audio focus, Wi-Fi and wake lock. The payload socket is read on its own
thread into a queue, which is the buffer. Its size and behaviour come from the app's
**Advanced audio settings** (3-dot menu of the main page), which a running stream picks up within
half a second:

| Setting | Default | Meaning |
|---|---|---|
| Buffer size | 100 ms | 50, 100, 200, 300, 400 or 500 ms of audio is queued before playing, and again after the audio ran out. With "Adaptive buffer" on it is the largest the buffer may become. |
| Adaptive buffer | off | Starts at 100 ms (or the buffer size, if that is smaller). Only when the audio ran out (underrun) the buffer takes one step up (200, 300, 400, 500 ms), at most one step every 2 s and never above the chosen size. It never shrinks while streaming, so on a good network it stays small. |
| Reduce delay | on | If even the lowest amount of audio that was ready (queued plus in the speaker) during a whole second was more than about 60 ms beyond the buffer, so not just a short burst, the audio is played at 1.2x speed (pitch unchanged) until only the buffer is left, then at normal speed again. Nothing is dropped, unless over 1 s extra piled up or the device can't change the speed. Off: the oldest audio is dropped when the queue grows past the buffer by 100 ms (or the buffer size, if that is more). |

## Device microphone -> computer (`micstream`)

| Direction | Type | Body | Payload |
|---|---|---|---|
| device -> computer | `kdeconnect.micstream` | `sampleRate`, `channels` (1), `encoding` (`pcm_s16le` or `opus`) | PCM or Opus stream |
| computer -> device | `kdeconnect.micstream.request` | `start: true`, optional `sampleRate`, `channels` | none |
| computer -> device | `kdeconnect.micstream.request` | `stop: true` | none |

The device may also start streaming on its own (switch on the device page); the computer then
treats the microphone as switched on.

Computer (GSConnect): when the stream starts it creates a virtual input "Phone Microphone"
(`module-null-sink` + `module-remap-source`) and plays the stream into it with `pacat`. The input is
removed again when the stream ends.
Device (Android): `AudioRecord` inside `MicStreamService`, a foreground service of type
`microphone`, using the voice communication source and the platform's `AcousticEchoCanceler` so
the speaker output is not picked up again (skipped if the device has none). Android only lets an
app start recording while it is visible or after the user taps a notification, so a `start`
request that arrives while the app is in the background shows a notification that has to be
tapped.

The service holds a Wi-Fi lock (low latency mode on Android 10+) and a partial wake lock while the
microphone is sent, so the stream also works with the screen off. The microphone is recorded on a
thread of its own with a priority for audio, into a queue of at most 200 ms (the `AudioRecord`
buffer is 200 ms). Recording therefore goes on while the network is slow and the connection to the
computer is held up. If the network stalls for longer than 200 ms, the oldest audio is dropped
(logged): the computer cannot catch up on delay, so old audio would only make the microphone lag
from then on. Audio recorded before the computer connects is dropped for the same reason, only the
last 40 ms is sent.

## Phone calls

* Microphone: while a call rings or is active, or Android silences the recording (it does that
  during calls), the stream stays open but only zeros are sent, so nothing of the call reaches the
  computer. The computer is not notified and just hears silence. When the call is over the audio
  continues by itself.
* Speaker: a short focus loss (notification, call on most phones) pauses playback and resumes
  it. If the phone app takes the audio focus permanently for a call, playback waits and resumes
  when the call ends. If no call shows up within 2 seconds the stream is stopped, as before.
* Not tested on real devices or with every dialer. If Android invalidates the recorder after a
  call, the microphone stream ends and has to be started again.

## Requirements

Computer: `sudo apt install pulseaudio-utils` (`parec`, `pacat`, `pactl`; also with PipeWire
through pipewire-pulse). For Opus also `sudo apt install gstreamer1.0-tools
gstreamer1.0-plugins-base gstreamer1.0-plugins-good` (only used while Opus is chosen). Device:
Android 6+, RECORD_AUDIO permission for the microphone; Android 10+ to send the microphone as Opus.

## Known limitations

There is no clock drift correction, but
the speaker stream cannot build up a delay: with "Reduce delay" on the device plays audio that
piled up at 1.2x speed until the delay is back to the buffer (the oldest audio is only dropped if
over 1 s extra piled up); with it off the oldest audio is dropped when more than the buffer plus
100 ms is waiting. A network stall or a fast sender clock so costs a short speed up or cut instead
of a lasting delay. With
several paired devices each gets its own virtual output, but only one stream can own the default output.
