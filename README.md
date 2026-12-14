# catwatcher

A proof of concept that watches a cat through home IP cameras:

- **Where it climbs:** an alert when it gets on the table and a notice when it is on the couch, including lying down and curled up, when the detector no longer recognizes it.
- **Litter box:** logs every visit, compares the sand before and after to estimate pee or poop, and warns when visits pile up in a short time, a possible sign of urinary obstruction.
- **Live view:** the `/live` page shows the cameras with the detections drawn on them, plus an event log with date, time and image.
- **Notifications (optional):** alerts arrive on Telegram with the image of the moment. The channel is pluggable, so others can be added.

Everything runs locally on your computer. No image leaves your home unless you turn on a notification channel: then the image of each notified event goes to that service (Telegram, for example).

The detector (YOLOv8, COCO) only tracks **the pet and people**. Cat and dog count as the same animal (`PET` on the video), because the model flips between the two labels on the same animal. It was designed for a home with a single pet.

### Example: one litter box visit

| During the visit (`/live`) | Sand after the visit |
| --- | --- |
| ![Live view of the litter box camera: the cat in a green detection box over the blue sand outline, with the daily counter on top and "CAT IN THE LITTER BOX (5s)" at the bottom](docs/images/cat-in-the-litter-box.jpg) | ![Sand comparison after the visit: the sand outline in magenta, two blue boxes where the box floor was exposed, and the verdict "DUG/COVERED (NOT VISIBLE)"](docs/images/sand-after-visit.jpg) |
| The detector finds the cat (green), the visit counts because its center is over the sand (blue outline), and the timer runs. | 15 s after the cat leaves, the sand is compared with the empty-box photo. Red marks poop, orange pee, blue exposed floor. Here the cat dug down to the floor and covered it, so nothing was visible; with `digToFloorMeansFeces: true` that exposed floor counts as poop. |

See [Litter box](#litter-box) for how the analysis works.

**Status:** built and tested in a single home, with 3 Intelbras Mibo iM4 cameras and one cat. The thresholds were tuned with few real visits. Expect to recalibrate them in your own setting.

> **Disclaimer**: this system estimates situations and behavior through computer vision on consumer cameras. Everything it says about the pet (including pee/poop in the litter box) is an estimate meaning "go take a look", never a diagnosis.

> **Privacy and security**: the `/live` page and the endpoints have no login. By default the server only accepts connections from the computer itself (`server.address: 127.0.0.1`). If you open it to your home network, anyone on that network can see the cameras. Never expose the port to the internet. Event images are stored in `data/`, outside git.

## Architecture

Ports & Adapters (hexagonal). The domain core knows nothing about camera vendors, stream formats or detection libraries: all of that is plugged in through interfaces in `domain/port`.

```
domain/
  entity/     -> Camera, TrackedObject, PetEvent, SurfaceRule, FixedSurface, SurfacePolygon, LitterBoxVisit, SandAnalysis...
  port/       -> CameraStreamPort, ObjectDetectorPort, EventRepositoryPort, NotifierPort

infrastructure/
  adapter/camera/   -> RtspCameraAdapter (generic), IntelbrasMiboUrlBuilder (only builds the URL), MockCameraAdapter
  adapter/detector/ -> DjlObjectDetector (YOLOv8s via ONNX Runtime)
  adapter/          -> FileEventRepository (event log in data/events/)
  adapter/notification/ -> TelegramNotifier (Telegram Bot API)
  factory/          -> CameraAdapterFactory (picks the adapter from the config's "vendor" field)
  config/           -> CameraConfigLoader (reads cameras.yaml)

application/
  service/    -> FrameIngestionService (pipeline for 1 camera), CameraOrchestrator (starts 1 pipeline per camera),
                 CentroidTracker, SceneMap, BehaviorAnalyzer, PresumedPetPresence,
                 LitterBoxAnalyzer, LitterSandMonitor, SandChangeAnalyzer, LiveFrameBroadcaster,
                 NotificationService (picks the events that notify, sends to every channel)

api/
  controller/ -> CameraController (/cameras), EventController (/events/*),
                 LiveViewController (/live), BehaviorController (/behavior/*), LitterBoxController (/litterbox/*),
                 NotificationController (/notifications/test)
```

### Per-camera flow

```
Frame (via CameraStreamPort)
  -> ObjectDetectorPort.detect()
  -> CentroidTracker.update()          (matches detections across frames -> TrackedObject)
  -> BehaviorAnalyzer + PresumedPetPresence (surfaces: table alert, couch notice -> PetEvent)
  -> LitterBoxAnalyzer + LitterSandMonitor (litter box camera only -> PetEvent)
  -> EventRepositoryPort.save()        (event log + image of the moment)
```

Each camera runs on its own thread (`CameraOrchestrator`), with automatic reconnection: one camera going down does not take the others with it.

## Intelbras Mibo iM4 / iM4C camera

The Mibo has no web interface of its own, but it exposes RTSP on port 554 (Dahua OEM standard) and ONVIF Profile S. `IntelbrasMiboUrlBuilder` is the **only class in the project** that knows anything specific about this brand: the rest of the pipeline only knows `CameraStreamPort`.

URL built: `rtsp://admin:{password}@{ip}:554/cam/realmonitor?channel={channel}&subtype={subtype}&unicast=true&proto=Onvif`

Ports seen on the device: **554** (RTSP), **80** (HTTP/ONVIF) and **37777** (proprietary Dahua/SDK protocol, used by the Mibo app).

**One-time setup, in the Mibo app, before using RTSP:**
1. Advanced > Network Settings > disable DHCP (fix the IP)
2. Write down the fixed IP
3. Settings > camera name > Device Label: that is the password (`admin` is the user)
4. **Do not change the default password in the app**: if you do, RTSP/ONVIF stop accepting it until the camera is factory reset

### Substream trap: use `subtype: 0`

The `subtype` in `extra` picks the stream, and the difference **is not just resolution**:

| subtype | Delivers | Aspect ratio |
|---|---|---|
| `1` (substream) | 640x480 | **4:3 - squashed image** |
| `0` (mainstream) | 1920x1080 | correct 16:9 |

The sensor is 16:9, but the substream delivers a 4:3 frame **without letterboxing**: the image arrives horizontally compressed, distorted in the pixels themselves. No CSS or display aspect-ratio tweak fixes it, because the error comes from the camera.

Use `subtype: 0` and let `FrameIngestionService` downscale the frame keeping the aspect ratio (`MAX_FRAME_WIDTH`). It is cheaper than it looks: the dominant cost is inference, not decoding.

### Credentials in logs

The camera password goes in the RTSP URL, and FFmpeg's informational banner prints that whole URL to stderr. `RtspCameraAdapter` raises FFmpeg's log level to `ERROR` (which also removes the per-frame swscaler spam) and masks credentials in any message it logs itself. **When adding a new log line that may contain a camera URL, pass it through `maskCredentials`.**

### Stuck RTSP read (`DeadlineReader`)

Once, the litter box camera got stuck inside `av_read_frame` for almost four hours. The camera kept sending a few bytes now and then, which reset FFmpeg's socket timeout, but no complete frame arrived. The call never returned, so the "10 s without frames" reconnection was never evaluated. `/live` showed the last frame frozen, and a litter box visit went unrecorded.

Now every native grabber call (`start`, `grabImage`, `stop`/`release`) runs on a dedicated thread per connection, with a deadline: 30 s to open and 15 s per read. When the deadline expires, the connection is abandoned and a new one is opened. Closing the old connection is queued on the same thread and only runs when the stuck read returns: closing the grabber with a read in progress would crash the JVM. If the read never returns, one thread and one socket are lost, but the camera is read again.

### Adding another camera vendor

1. If it speaks RTSP: create an `XyzUrlBuilder` (like the Mibo one) and register it in `CameraAdapterFactory`.
2. If it does **not** speak RTSP (proprietary/P2P protocol): implement `CameraStreamPort` in a new adapter and register it in the factory.

Nothing in `application/` or `api/` needs to change.

## Running locally

Requires **Java 26+**, Maven and `curl`. Tested on macOS (Apple Silicon); `run.sh` also finds Java the Linux way. Runs on Spring Boot 4.1 (Jackson 3: the `groupId` is `tools.jackson`, no longer `com.fasterxml.jackson`; use the new one when adding a Jackson module).

```bash
./run.sh --mock      # simulated camera, to see the system start
```

The first time, `run.sh` downloads the YOLOv8s weights (~43 MB) into `src/main/resources/models/`. Then it opens `http://localhost:8080/live`.

To use real cameras:

```bash
cp config/cameras.example.yaml config/cameras.yaml
# edit: IP and password of each camera, outlines of the table, couch and sand
./run.sh
```

`run.sh` uses `config/cameras.yaml` whenever it exists. That file is in `.gitignore` because it holds the camera passwords. Outlines are in pixels of the frame downscaled to 960 wide; measure them on the framing the `/live` page shows.

To open the page on your phone or another computer on your home network (see the security note at the top):

```bash
./run.sh -- --server.address=0.0.0.0
```

Without `run.sh`: download the model with `curl -L -o src/main/resources/models/yolov8s.onnx https://github.com/ultralytics/assets/releases/download/v8.4.0/yolov8s.onnx` and run `mvn spring-boot:run -Dspring-boot.run.arguments=--catwatcher.cameras-config=file:./config/cameras.yaml`.

### Tests

```bash
mvn test
```

Some tests (`LitterRealVisitTest`, `LitterNightInoxTest` and one case in `SandOccupancyTest`) use real photos of a litter box in `data/litterbox/`, which are not in the repository. Without the photos they are skipped.

### Generated data

Everything the system writes goes to `data/`, outside git:
- `data/events/`: event log (`events.jsonl`) and the image of each event.
- `data/litterbox/<camera>/`: before, after and diff photos of each litter box visit.
- `data/presence/<camera>/`: images from when the pet vanishes from the detector on a surface, for calibration.

Endpoints (no authentication):
- `GET /cameras`: camera list (no credentials)
- `GET /live`: live view of all cameras (MJPEG, annotated frames)
- `GET /events?cameraId=`: raw events (all cameras, or one)
- `GET /events/log`: event log stored in `data/events/` (what shows below the cameras on `/live`)
- `GET /events/image`: image of an event in the log
- `GET /behavior/{cameraId}`: time per surface, visits and activity per hour
- `GET /behavior/{cameraId}/scene`: semantic map of the room discovered by the camera
- `GET /litterbox/{cameraId}`: litter box visit history (only on a camera with `litterBox` configured)
- `POST /notifications/test`: sends a test message to every configured notification channel

### Notifications (Telegram)

Off until configured. Each event of a chosen type is sent with its image: the video frame of the moment, or the sand diff for a litter box result. By default only the events that call for a look notify: `FORBIDDEN_SURFACE`, `LITTER_BOX_FREQUENCY` and `LITTER_BOX_ELIMINATION`. `PET_ON_SURFACE` and `LITTER_BOX_VISIT` happen many times a day; add them to `events` if you want them too.

1. In Telegram, talk to **@BotFather**, send `/newbot` and copy the token.
2. Send any message to your new bot, then open `https://api.telegram.org/bot<token>/getUpdates` and copy `result[].message.chat.id`. For a group, add the bot to it and send a message there (the group id is negative).
3. Configure and restart:

```bash
cp config/notifications.example.yaml config/notifications.yaml
# edit: bot-token, chat-id and, if you want, the list of events
./run.sh
curl -X POST http://localhost:8080/notifications/test
```

`config/notifications.yaml` is in `.gitignore` because the token gives control of the bot. Environment variables work too (`CATWATCHER_NOTIFICATIONS_TELEGRAM_BOT_TOKEN`, `CATWATCHER_NOTIFICATIONS_TELEGRAM_CHAT_ID`).

Sending runs on its own thread, so a slow or unreachable Telegram never holds a camera. A failed send is retried up to 3 times (honoring Telegram's rate limit), then logged and dropped: notifications are not queued across restarts.

**Another channel** (e-mail, ntfy, WhatsApp...): implement `NotifierPort` in a new `@Component` under `infrastructure/adapter/notification/`. `NotificationService` finds every enabled channel and sends to all of them; nothing else changes.

## Object detection

`DjlObjectDetector` runs **YOLOv8s** (official Ultralytics ONNX weights, `src/main/resources/models/`) on DJL's ONNX Runtime engine. Pre/post-processing is done by hand (aspect-preserving letterbox, decoding of the `[1,84,8400]` tensor and per-class NMS) because DJL does not ship YOLOv8 in its model zoo.

An SSD-ResNet50 from the model zoo was tried first and dropped: in a real scene (a partially occluded person under infrared light) it produced **no** `person` proposal at all, and only classified the TV as a `microwave`.

Limits measured in the field that no threshold tweak fixes:
- A lying or heavily occluded subject sits at ~30-40% confidence: intermittent detection.
- Covered furniture (a couch with a blanket) or furniture seen at an oblique angle (a table) may simply not be recognized, which disables the rules that depend on it.

### Cost and `detectionFps`

Inference is the bottleneck. `detectionFps` in `cameras.yaml` decouples the detection rate from the video rate: frames are still read and streamed at the full rate, and between inferences the overlay reuses the last boxes (no flicker).

Measured on an Apple M2 Pro (12 cores), **one** camera, YOLOv8s at 960px:

| `detectionFps` | CPU | Published video |
|---|---|---|
| absent (every frame) | ~520% | 8 fps |
| `3` | ~175% | 8 fps |

Each camera is an independent pipeline, so cost scales with the number of cameras. On weak hardware, a low `detectionFps` is the most effective tweak; swapping `yolov8s` for `yolov8n` cuts another ~3x, but `n` is exactly the one that failed on the occlusion cases, so it is only worth it where the scene is easy (e.g. a camera framing just the litter box).

### Where the memory really is

The Java heap is **~28 MB used / 70 MB reserved** in a ~400 MB process. The rest is native memory: the ONNX Runtime session, OpenCV/FFmpeg buffers and the loaded model.

That rules out any heap-focused optimization up front: `-XX:+UseCompactObjectHeaders`, for instance, was measured and rejected, since compressing object headers targets exactly the slice that is not the problem. To really reduce memory, the targets are `MAX_FRAME_WIDTH`, the model size and the number of cameras.

### Virtual threads

`spring.threads.virtual.enabled=true` is on: every `/live/{camera}/stream` viewer holds a long connection in a blocking loop, which is the profile virtual threads solve. Verified that Tomcat no longer keeps any platform `http-nio-exec` thread.

Do not confuse them with the camera threads: those come from a dedicated pool in `CameraOrchestrator` and **must stay platform threads**, since they are CPU-bound and make native calls.

### Detected furniture instead of pixel polygons

`SceneMap` builds the room's semantic map from detected furniture: it matches detections by IoU, smooths the box and only promotes to a reliable surface what has been seen several times. The rule becomes **semantic** (`cat on DINING_TABLE`) instead of positional, so it does not break when the resolution or angle changes.

Since the generic detector hallucinates furniture (observed: two `TOILET`s in a living room, one of them on the robot vacuum), `expectedSurfaces` in `cameras.yaml` declares which furniture exists in that framing; the rest is discarded. Still no coordinates at all.

Known limit: 2D overlap is not proof of 3D contact; an animal walking **in front of** the couch reads as being **on** it. The contact-point heuristic (bottom of the box) reduces the error, it does not remove it.

### Hand-marked surfaces (`fixedSurfaces`)

When the detector does not recognize the furniture reliably (at night, in infrared, the tabletop came out as "chair" or not at all), the surface is marked in `cameras.yaml` as an outline (`points`, in pixels of the 960-wide frame). The outline follows the perspective; a rectangle would catch floor and chairs in the corners. It always applies and replaces detection of that class on the camera. If the furniture or the camera moves, redo the points.

- `forbiddenSurfaces`: red alert on the video + a `FORBIDDEN_SURFACE` event (e.g. cat on the table).
- `infoSurfaces`: notice in a black banner + a `PET_ON_SURFACE` event when the episode starts (e.g. cat on the couch or the backrest: `COUCH_BACKREST`, which only exists by marking).
- The notice stays on screen for 20 s after the pet was last seen there: at night the detector loses the cat for several seconds in a row.

### A lying pet the detector loses (`PresumedPetPresence`)

A cat curled up on the couch becomes a fur shape without a head or ears: the detector does not recognize it (measured at night: nothing even at 10% confidence, with or without enhancement, even at full resolution). For surfaces with a pet rule (`forbiddenSurfaces`/`infoSurfaces`), two clues together keep the alert or notice:

1. **Memory:** the pet was last seen on the surface and did not show up anywhere else afterwards.
2. **Image:** the spot where it was seen is still different from the reference photo of the empty room (taken after 60 s with nobody around), discounting light changes. When the difference is gone for 3 readings, it left without being seen.

If it vanished **near** the surface (for example, last seen mid-jump in front of the couch), it is only presumed if the surface itself changed; without a reference photo to compare, nothing is presumed. At night the change threshold is lower (8 levels instead of 18): curled up, the cat has the same mean brightness as the seat, and only the texture changes. Every vanish near or on a watched surface goes to the log, with images.

The video shows, for example, `CAT ON THE COUCH (NOT DETECTED FOR 5 MIN, SHAPE STILL THERE)`. With no way to compare (no reference, lights turned on or off in between, a person in front), only memory counts, for up to 10 minutes (`PRESUMED`). Every start and end is saved in `data/presence/<camera>/`, with the reference, to calibrate the thresholds, which are **not yet calibrated on a real couch**.

Event log: if the detector saw the pet **on** the surface and the presumption lasts the rule's `afterSeconds`, the entry is logged (`ALERT: CAT ON THE TABLE (NOT DETECTED, ...)`). The exit (`CAT LEFT THE TABLE UNDETECTED`) is only logged if the entry was. The name comes from the rule, not from the class the detector guessed. Vanishing only *near* the surface does not go to the log: a child walking next to the table, classified as a dog by the detector, used to become "left the table". Before that fix, the presumption marked the episode as ongoing without logging the entry, and real cat-on-table alerts were lost.

### Litter box

A dedicated camera, from above. With `litterBox.sandArea` (the sand outline), a visit only counts with the pet's center over the sand (20 px margin); the mat next to it is left out. `LitterBoxAnalyzer` records entry, duration and phases from the motion signature (still = likely elimination; a long path with little net displacement = digging/covering).

**Pee vs. poop** comes from the sand, not from movement: `LitterSandMonitor` keeps a reference photo with the box empty, freezes it during the visit and, 15 s after nobody appears in the image anymore, compares it with the sand afterwards (`SandChangeAnalyzer`, in grayscale so it works in infrared, discounting global light changes). A small, elongated, very dark spot = likely poop; a larger, rounded, moderately darkened clump = likely pee; churned sand without a spot = dug/covered (it may have eliminated and covered it). The result goes to the visit (`GET /litterbox/{cameraId}`), to a `LITTER_BOX_ELIMINATION` event and to the video; before/after/diff images are kept in `data/litterbox/<camera>/`. **The thresholds have not been calibrated with many real visits**: use the saved images to tune them.

By day, color counts too: a spot without the sand color is the exposed box floor, not pee. With `digToFloorMeansFeces: true` (the cat's habit: when it poops it digs down to the floor), an exposed floor after the visit counts as poop. In infrared there is no color: the exposed stainless steel goes almost black (measured: 37% of the sand brightness), and a spot with a good part below 50% of the expected brightness counts as exposed floor, never pee. At night poop and steel look the same; with the habit on, both become poop.

**Night (infrared).** The comparison is by **ratio** (after/before), not by subtraction: the camera's own IR light is uneven and exposure changes multiplicatively. Amplification in dark areas is capped at 1.5x (wall shadow) and pee must be rounded (elongation ≤ 3). The before and after photos are the **average of the last 5 readings** with the box empty, which reduces noise. With `nightContrastBoost: true` on the camera, the image sent to the detector gets CLAHE (local contrast) when the camera is in IR; the video and the sand comparison do not use it, because CLAHE adapts to each image and would create false differences. Inverting the colors does not help: the difference just flips sign, and the detector was trained on normal photos.

**Experimental - poop seen during the visit** (`watchDuringVisit: true`): `LitterDuringVisitWatcher` compares, on every reading, the visible sand with the before photo, ignoring the cat and people (with a 20% margin for the shadow). It only accepts a poop-like spot near the cat and in the same place in consecutive readings (2 by day, 3 at night). It shows `POOP SEEN (EXP)` on the video and `experimentalFecesSightings` on the visit, and saves up to 3 frames `<time>-during-N.jpg`; **it does not change the daily count**. `visitDetectionFps` raises the reading rate only while a visit is open. The camera angle and the cat's body greatly limit what can be seen.

**A cat the detector loses inside the box** (`SandOccupancy`): once the cat stayed about 3 minutes curled up in the box, and the detector kept losing it. The visit closed and reopened: one trip became three and triggered the frequency alert. The "before" and "after" photos came out with the cat in them, and its body became a "pee spot" (33.6% and 64.9% of the sand "disturbed", against 9.3% for a real visit digging down to the floor). Now, even without a detection, the image tells whether the sand is occupied through two signals:
- **motion:** more than 2% of the sand changed between two consecutive readings, discounting exposure changes;
- **large change:** more than 25% of the sand differs from the empty box.

While either holds, the visit does not close and no sand photo is taken. A large change that stays still for 5 minutes is accepted as really disturbed sand (litter change, a huge dig). The absence grace period (`absenceGraceSeconds`) went from 5 s to 30 s. **Limit:** the image only holds a visit the detector opened. If the detector never sees the cat, as can happen at night, the visit is not recorded.

It raises `LITTER_BOX_FREQUENCY` when visits cluster in a short window: the urinary obstruction pattern (FLUTD), which is a veterinary emergency. **It is a "something changed, go take a look" signal, never a diagnosis.**

## What is missing for production (TODOs left in the code)

- **Real persistence**: `FileEventRepository` writes events to a JSONL file in `data/events/`, which is enough for one home. Litter box visits and behavior statistics still live only in memory and are lost on restart. A database (SQLite, for example) would fix it; the `EventRepositoryPort` interface already isolates that swap.
- **Authentication**: the endpoints have no login. That is why the server only listens on `127.0.0.1` by default.
- **Tracker**: `CentroidTracker` is greedy by proximity; when the cat and a person cross paths the ids can swap. ByteTrack would handle that better.
- **Individual identity**: a bounding box does not tell one animal from another. With two or more cats, all behavior and litter box statistics get mixed up, and the health data loses much of its value.
- **Sand calibration**: the `SandChangeAnalyzer` thresholds are a starting point; tune them with images of real visits in `data/litterbox/`.

## License

The code in this repository is under the MIT license (see `LICENSE`).

The detector uses Ultralytics' **YOLOv8s** weights, which are not in the repository: `run.sh` downloads them on first run. Those weights are distributed under the **AGPL-3.0**. For personal use at home this changes nothing. To use the project in a product or service, read the Ultralytics license or swap the detector for a permissively licensed model by implementing `ObjectDetectorPort`.

Intelbras and Mibo are trademarks of their respective owners. This project is not affiliated with them.
