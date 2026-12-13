package com.catwatcher.infrastructure.adapter.camera;

import com.catwatcher.domain.port.CameraStreamPort;
import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.Frame;
import org.bytedeco.javacv.OpenCVFrameConverter;
import org.bytedeco.opencv.opencv_core.Mat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.bytedeco.ffmpeg.global.avutil.AV_LOG_ERROR;
import static org.bytedeco.ffmpeg.global.avutil.av_log_set_level;

/**
 * Generic adapter for any camera that speaks RTSP - works for the Intelbras
 * Mibo iM4 (see IntelbrasMiboUrlBuilder) and for any other vendor exposing an
 * RTSP endpoint, with no vendor-specific code here.
 */
public class RtspCameraAdapter implements CameraStreamPort {

    private static final Logger log = LoggerFactory.getLogger(RtspCameraAdapter.class);

    /** Captures the password between "://user:" and "@" in an RTSP URL, to mask it before logging. */
    private static final Pattern CREDENTIALS_IN_URL = Pattern.compile("(://[^:/@]*:)[^@]*(@)");

    static {
        // FFmpeg's info banner prints the FULL URL, with the camera password in
        // plain text, straight to stderr - and also floods the log with swscaler
        // warnings on every frame. Raising the level to ERROR cuts both. The
        // useful part of the banner (resolution/fps) is logged below, without
        // credentials.
        av_log_set_level(AV_LOG_ERROR);
    }

    /**
     * A camera that is down retries forever. Without this, the log would get a
     * message every 5s forever (~17 thousand lines per day per camera) and
     * drown everything else.
     */
    private static final int FAILURE_LOG_INTERVAL = 60;

    /**
     * RTSP socket I/O timeout, in microseconds. The option has been called
     * "timeout" since FFmpeg 5; the old "stimeout" is silently ignored by 6.x -
     * that is how a dropped stream once hung the read for hours.
     */
    private static final String SOCKET_TIMEOUT_MICROS = "5000000";

    /**
     * With no valid frame for this long, the connection is considered dead and
     * reopened. Covers the case where FFmpeg throws no error and just returns
     * null forever (end of stream after the camera's Wi-Fi drops or the
     * computer sleeps).
     */
    private static final long STALL_TIMEOUT_MS = 10_000;

    /**
     * Deadline of a single read call. A frame arrives every 50ms (20fps); if
     * the call does not return within this time, it is stuck inside FFmpeg - a
     * case {@link #STALL_TIMEOUT_MS} does not cover, because it is only
     * evaluated when the read returns. See {@link DeadlineReader}.
     */
    private static final long READ_DEADLINE_MS = 15_000;

    /** Deadline to open the stream (DESCRIBE/SETUP/PLAY and the first packets). */
    private static final long CONNECT_DEADLINE_MS = 30_000;

    private static final Pattern HOST_IN_URL = Pattern.compile("@([^:/]+)");

    private final String rtspUrl;
    private final String readerThreadName;
    private final OpenCVFrameConverter.ToMat converter = new OpenCVFrameConverter.ToMat();
    private FFmpegFrameGrabber grabber;
    /** Thread that makes every native call of the current {@link #grabber}. */
    private DeadlineReader reader;
    private int consecutiveFailures;
    private long lastFrameAtMs;

    /**
     * FFmpeg AVERROR codes for HTTP/RTSP 401 and 403 (FFERRTAG(0xF8,'4','0','1')
     * and '403'), which show up in the grabber's exception message.
     */
    private static final String AVERROR_UNAUTHORIZED = "-825242872";
    private static final String AVERROR_FORBIDDEN = "-858797304";
    private static final long AUTH_BACKOFF_INITIAL_MS = 60_000;
    private static final long AUTH_BACKOFF_MAX_MS = 30 * 60_000;

    /**
     * Current wait after an authentication failure, and until when not to try
     * again. Dahua/Intelbras cameras lock the login (start answering 403)
     * after a few failures, and FFmpeg also makes a request without
     * credentials before authenticating. Retrying every 5s with a wrong
     * password kept the camera locked - even for the right password, once
     * fixed.
     */
    private long authBackoffMs;
    private long authBlockedUntilMs;

    public RtspCameraAdapter(String rtspUrl) {
        this.rtspUrl = rtspUrl;
        Matcher host = HOST_IN_URL.matcher(rtspUrl);
        this.readerThreadName = "rtsp-" + (host.find() ? host.group(1) : "camera");
    }

    @Override
    public void connect() {
        if (System.currentTimeMillis() < authBlockedUntilMs) {
            return;
        }
        FFmpegFrameGrabber candidate = new FFmpegFrameGrabber(rtspUrl);
        candidate.setOption("rtsp_transport", "tcp");
        candidate.setOption("timeout", SOCKET_TIMEOUT_MICROS);
        DeadlineReader candidateReader = new DeadlineReader(readerThreadName);
        try {
            candidateReader.read(() -> {
                candidate.start();
                return null;
            }, CONNECT_DEADLINE_MS);
            grabber = candidate;
            reader = candidateReader;
            consecutiveFailures = 0;
            authBackoffMs = 0;
            lastFrameAtMs = System.currentTimeMillis();
            log.info("Connected to RTSP stream {} ({}x{} @ {} fps)", maskCredentials(rtspUrl),
                    grabber.getImageWidth(), grabber.getImageHeight(), Math.round(grabber.getFrameRate()));
        } catch (TimeoutException e) {
            log.warn("RTSP stream {} did not open within {}s, abandoning the attempt",
                    maskCredentials(rtspUrl), CONNECT_DEADLINE_MS / 1000);
            candidateReader.abandon(() -> releaseQuietly(candidate));
        } catch (Exception e) {
            if (isAuthFailure(e)) {
                backOffAfterAuthFailure(e);
            } else {
                logConnectionFailure(e);
            }
            candidateReader.abandon(() -> releaseQuietly(candidate));
        }
    }

    static boolean isAuthFailure(Exception e) {
        String message = e.getMessage();
        return message != null
                && (message.contains(AVERROR_UNAUTHORIZED) || message.contains(AVERROR_FORBIDDEN));
    }

    private void backOffAfterAuthFailure(Exception e) {
        authBackoffMs = authBackoffMs == 0 ? AUTH_BACKOFF_INITIAL_MS : Math.min(authBackoffMs * 2, AUTH_BACKOFF_MAX_MS);
        authBlockedUntilMs = System.currentTimeMillis() + authBackoffMs;
        String kind = e.getMessage().contains(AVERROR_FORBIDDEN)
                ? "403 (login locked by the camera or access denied)"
                : "401 (username/password rejected)";
        log.warn("Camera {} rejected authentication: {}. Next attempt in {}s - check the password in cameras.yaml",
                maskCredentials(rtspUrl), kind, authBackoffMs / 1000);
    }

    /** Closes a grabber that failed to start, without leaving native resources behind. */
    private static void releaseQuietly(FFmpegFrameGrabber failed) {
        try {
            failed.release();
        } catch (Exception ignored) {
            // it already failed to open; nothing to do
        }
    }

    /** Logs the first failure in full and then only every {@link #FAILURE_LOG_INTERVAL} attempts. */
    private void logConnectionFailure(Exception e) {
        consecutiveFailures++;
        if (consecutiveFailures == 1) {
            log.warn("Failed to connect to RTSP stream {}: {}", maskCredentials(rtspUrl),
                    maskCredentials(e.getMessage()));
        } else if (consecutiveFailures % FAILURE_LOG_INTERVAL == 0) {
            log.warn("RTSP stream {} still unreachable after {} attempts: {}", maskCredentials(rtspUrl),
                    consecutiveFailures, maskCredentials(e.getMessage()));
        } else {
            log.debug("Failed to connect to RTSP stream {} (attempt {})",
                    maskCredentials(rtspUrl), consecutiveFailures);
        }
    }

    /** Never log a raw camera URL: it carries the device password. */
    private static String maskCredentials(String text) {
        return text == null ? null : CREDENTIALS_IN_URL.matcher(text).replaceAll("$1***$2");
    }

    @Override
    public Mat readFrame() {
        if (grabber == null) {
            return null;
        }
        try {
            FFmpegFrameGrabber current = grabber;
            Frame frame = reader.read(current::grabImage, READ_DEADLINE_MS);
            if (frame == null) {
                if (System.currentTimeMillis() - lastFrameAtMs > STALL_TIMEOUT_MS) {
                    log.warn("RTSP stream {} without frames for more than {}s, reconnecting",
                            maskCredentials(rtspUrl), STALL_TIMEOUT_MS / 1000);
                    disconnect();
                }
                return null;
            }
            lastFrameAtMs = System.currentTimeMillis();
            return converter.convert(frame);
        } catch (TimeoutException e) {
            log.warn("RTSP stream {} hung: the read did not return within {}s. Abandoning the connection and reconnecting",
                    maskCredentials(rtspUrl), READ_DEADLINE_MS / 1000);
            disconnect();
            return null;
        } catch (Exception e) {
            log.warn("Failed to read a frame, marking the connection as lost: {}", maskCredentials(e.getMessage()));
            disconnect();
            return null;
        }
    }

    @Override
    public boolean isConnected() {
        return grabber != null;
    }

    /**
     * Drops the current connection. Closing runs on its read thread, after any
     * read still stuck - never in parallel on the same grabber, which would
     * crash the JVM. If the read never returns, the thread and the socket are
     * lost, but the camera is read again through a new connection.
     */
    @Override
    public void disconnect() {
        if (grabber == null) {
            return;
        }
        FFmpegFrameGrabber closing = grabber;
        grabber = null;
        reader.abandon(() -> {
            try {
                closing.stop();
                closing.release();
            } catch (Exception e) {
                log.warn("Error closing the grabber: {}", maskCredentials(e.getMessage()));
            }
        });
        reader = null;
    }
}
