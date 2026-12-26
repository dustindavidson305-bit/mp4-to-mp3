# MP4 to MP3

Android 15 (minSdk 29, targetSdk 35) MP4-to-MP3 converter for Delukz.

- Pick one or more videos via the system file picker (no broad storage
  permission), or Open-with/Share a video into the app.
- Extracts the audio track with MediaExtractor + MediaCodec (streaming,
  large files OK), encodes real MP3 with jump3r (pure-Java LAME port,
  LGPL-2.1, see NOTICE) at 128/192/256/320 kbps.
- Saves to Music/MP4toMP3 via MediaStore; progress bar, cancel, open/share.

Install: download `mp4tomp3.apk` from the latest release.
