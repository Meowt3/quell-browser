"""Loopback-only playback regression fixture. Run with Python on the Android device.

Open http://127.0.0.1:19881/history.html in an isolated profile. For each
link, tap Play locally, confirm an active audio track and press Android Back.
Both paths should show the original page with no active track. A normal tab
switch may continue playback. Inspect Android's dumpsys audio for the test
UID only. The WAV contains silence and needs no download or microphone.
"""
import tempfile
import wave
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path


def populate(directory):
    (directory / "history.html").write_text("""<!doctype html>
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Quell playback history</title>
<a href="/media.html" style="display:block;padding:28px">Normal link</a>
<button style="padding:24px" onclick="window.open('/media.html')">New window</button>
""", encoding="utf-8")
    (directory / "media.html").write_text("""<!doctype html>
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Quell playback check</title>
<button style="padding:24px" onclick="a.play()">Play locally</button>
<audio id="a" loop src="silent.wav"></audio><p id=s></p>
<script>
const a = document.getElementById("a"), s = document.getElementById("s");
a.onplay = () => s.textContent = "playing";
a.onpause = () => s.textContent = "paused";
</script>
""", encoding="utf-8")
    with wave.open(str(directory / "silent.wav"), "wb") as stream:
        stream.setparams((1, 2, 16000, 0, "NONE", "not compressed"))
        stream.writeframes(bytes(2 * 16000 * 12))


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as root:
        populate(Path(root))
        handler = partial(SimpleHTTPRequestHandler, directory=root)
        with ThreadingHTTPServer(("127.0.0.1", 19881), handler) as server:
            server.serve_forever()
