package com.catwatcher.api.controller;

import com.catwatcher.application.service.CameraOrchestrator;
import com.catwatcher.application.service.LiveFrameBroadcaster;
import com.catwatcher.domain.entity.Camera;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Live view, without authentication (see README), meant for local/home
 * network use: an HTML page that lists every camera in cameras.yaml, each
 * with its own MJPEG stream (frames already annotated with the detections of
 * {@link com.catwatcher.domain.port.ObjectDetectorPort}).
 */
@RestController
public class LiveViewController {

    private static final Logger log = LoggerFactory.getLogger(LiveViewController.class);
    private static final long STREAM_INTERVAL_MS = 120;
    private static final String BOUNDARY = "frame";

    private final CameraOrchestrator orchestrator;
    private final LiveFrameBroadcaster liveFrameBroadcaster;

    public LiveViewController(CameraOrchestrator orchestrator, LiveFrameBroadcaster liveFrameBroadcaster) {
        this.orchestrator = orchestrator;
        this.liveFrameBroadcaster = liveFrameBroadcaster;
    }

    @GetMapping(value = "/live", produces = MediaType.TEXT_HTML_VALUE)
    public String page() {
        List<Camera> cameras = orchestrator.cameras();
        StringBuilder cards = new StringBuilder();
        for (Camera camera : cameras) {
            cards.append(cameraCardHtml(camera));
        }
        if (cameras.isEmpty()) {
            cards.append("<p class=\"empty\">No camera configured in cameras.yaml.</p>");
        }
        String template = """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1">
                  <title>catwatcher - live view</title>
                  <style>
                    :root { color-scheme: dark; }
                    body { margin:0; padding:24px; background:#0f1115; color:#e6e6e6; font-family:-apple-system,Segoe UI,Roboto,sans-serif; }
                    h1 { font-size:20px; font-weight:600; margin:0 0 20px; }
                    .grid { display:grid; grid-template-columns:repeat(auto-fit, minmax(min(100%, 480px), 1fr)); gap:20px; }
                    .card { background:#171a21; border:1px solid #262b36; border-radius:10px; overflow:hidden; }
                    .card img { display:block; width:100%; aspect-ratio:16 / 9; object-fit:contain; background:#000; }
                    .meta { padding:12px 14px; }
                    .meta h2 { font-size:15px; margin:0 0 6px; display:flex; align-items:center; gap:8px; }
                    .badge { display:inline-block; width:8px; height:8px; border-radius:50%; background:#555; }
                    .badge.live { background:#3ddc84; box-shadow:0 0 6px #3ddc84; }
                    .row { font-size:12px; color:#9aa0ab; display:flex; justify-content:space-between; margin-top:3px; }
                    .empty { color:#9aa0ab; }
                    h2.section { font-size:17px; font-weight:600; margin:32px 0 12px; }
                    .log { background:#171a21; border:1px solid #262b36; border-radius:10px; overflow:auto; max-height:70vh; }
                    .log table { width:100%; border-collapse:collapse; font-size:13px; }
                    .log th { position:sticky; top:0; background:#1d212a; text-align:left; font-weight:600; color:#9aa0ab; padding:9px 12px; border-bottom:1px solid #262b36; white-space:nowrap; }
                    .log td { padding:8px 12px; border-bottom:1px solid #20242d; vertical-align:top; }
                    .log td.when { white-space:nowrap; font-variant-numeric:tabular-nums; }
                    .log td.type { white-space:nowrap; }
                    .log tr.FORBIDDEN_SURFACE td.type { color:#ff6b6b; font-weight:600; }
                    .log a { color:#7cb7ff; }
                    .log .none { color:#5c6370; }
                  </style>
                </head>
                <body>
                  <h1>catwatcher &mdash; live cameras</h1>
                  <div class="grid">
                    __CARDS__
                  </div>
                  <h2 class="section">Event log</h2>
                  <div class="log">
                    <table>
                      <thead><tr><th>Date and time</th><th>Camera</th><th>Event</th><th>Details</th><th>Image</th></tr></thead>
                      <tbody id="events"><tr><td colspan="5" class="none">loading...</td></tr></tbody>
                    </table>
                  </div>
                  <script>
                    // Refreshes the log every 5 s without reloading the page (the videos keep playing).
                    async function loadEvents() {
                      try {
                        const response = await fetch('/events/log?limit=200');
                        const events = await response.json();
                        const body = document.getElementById('events');
                        body.replaceChildren();
                        if (events.length === 0) {
                          const row = body.insertRow();
                          const cell = row.insertCell();
                          cell.colSpan = 5; cell.className = 'none'; cell.textContent = 'no events yet';
                          return;
                        }
                        for (const e of events) {
                          const row = body.insertRow();
                          row.className = e.type;
                          const cells = [e.dateTime, e.cameraName, e.typeLabel, e.details];
                          const classes = ['when', '', 'type', ''];
                          cells.forEach((text, i) => {
                            const cell = row.insertCell();
                            cell.textContent = text ?? '';
                            if (classes[i]) cell.className = classes[i];
                          });
                          const image = row.insertCell();
                          if (e.imageUrl) {
                            const link = document.createElement('a');
                            link.href = e.imageUrl; link.target = '_blank'; link.rel = 'noopener';
                            link.textContent = 'view image';
                            image.appendChild(link);
                          } else {
                            image.className = 'none'; image.textContent = '-';
                          }
                        }
                      } catch (err) {
                        // server restarting: try again on the next cycle
                      }
                    }
                    loadEvents();
                    setInterval(loadEvents, 5000);
                  </script>
                </body>
                </html>
                """;
        return template.replace("__CARDS__", cards.toString());
    }

    private String cameraCardHtml(Camera camera) {
        boolean live = liveFrameBroadcaster.isLive(camera.id());
        // 960x540 (16:9, working width) until the first frame arrives.
        LiveFrameBroadcaster.FrameSize size = liveFrameBroadcaster.frameSize(camera.id())
                .orElse(new LiveFrameBroadcaster.FrameSize(960, 540));
        String resolution = liveFrameBroadcaster.sourceSize(camera.id())
                .map(source -> source.width() == size.width() && source.height() == size.height()
                        ? "%dx%d".formatted(source.width(), source.height())
                        : "%dx%d (processed at %dx%d)".formatted(source.width(), source.height(),
                                size.width(), size.height()))
                .orElse("waiting for the first frame");
        return """
                <div class="card">
                  <img src="/live/%s/stream" alt="%s" width="%d" height="%d" onerror="this.src='';">
                  <div class="meta">
                    <h2><span class="badge %s"></span>%s</h2>
                    <div class="row"><span>ID</span><span>%s</span></div>
                    <div class="row"><span>Vendor</span><span>%s</span></div>
                    <div class="row"><span>Resolution</span><span>%s</span></div>
                    <div class="row"><span>Status</span><span>%s</span></div>
                  </div>
                </div>
                """.formatted(
                camera.id(), camera.name(), size.width(), size.height(),
                live ? "live" : "", camera.name(),
                camera.id(),
                camera.connection().vendor(),
                resolution,
                live ? "live" : "no signal");
    }

    @GetMapping("/live/{cameraId}/stream")
    public void stream(@PathVariable String cameraId, HttpServletResponse response) throws IOException {
        boolean exists = orchestrator.cameras().stream().anyMatch(c -> c.id().equals(cameraId));
        if (!exists) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Camera not found: " + cameraId);
        }

        response.setContentType("multipart/x-mixed-replace; boundary=" + BOUNDARY);
        OutputStream out = response.getOutputStream();
        try {
            while (true) {
                byte[] jpeg = liveFrameBroadcaster.latestJpeg(cameraId);
                if (jpeg != null) {
                    out.write(("--" + BOUNDARY + "\r\n"
                            + "Content-Type: image/jpeg\r\n"
                            + "Content-Length: " + jpeg.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.write(jpeg);
                    out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                }
                Thread.sleep(STREAM_INTERVAL_MS);
            }
        } catch (IOException e) {
            log.debug("Client disconnected from the {} stream: {}", cameraId, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
