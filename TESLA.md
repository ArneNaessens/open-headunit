# Tesla AA (fork of Open Headunit)

Shows Android Auto in the Tesla browser, using only your Android phone.

## How it works
- Open Headunit runs in **Self-Mode**: Android Auto on your phone projects to this app on the same phone.
- Every H.264 frame of the Android Auto picture is also streamed over a WebSocket to a small web page the
  app serves on port **8080**. Touches on the Tesla screen are sent back to Android Auto.
- The page decodes with WebCodecs when the browser allows it (secure context), otherwise with the bundled
  Broadway software decoder (H.264 baseline), drawing to a canvas.

## Use
1. In Android Auto on the phone: Settings → tap *Version* 10× → ⋮ → **Start head unit server**.
2. Turn on the phone's hotspot and connect the Tesla to it.
3. Open **Tesla AA** and start Self-Mode (Wi-Fi / Headunit Server).
4. In the Tesla browser open `http://<phone-hotspot-ip>:8080` (the app logs the address; often `192.168.x.1`).
   Add `?sw` to force the software decoder.

The video codec is forced to H.264 and the package id is `com.andrerinas.headunitrevived.tesla`, so it
installs next to the official app.

Code: `app/src/main/java/com/andrerinas/openheadunit/tesla/`, page: `app/src/main/assets/tesla/`.
Broadway decoder: BSD-3-Clause, see `assets/tesla/BROADWAY_LICENSE.txt`.
