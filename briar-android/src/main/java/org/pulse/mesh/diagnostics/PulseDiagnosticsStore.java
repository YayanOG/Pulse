package org.pulse.mesh.diagnostics;

import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.util.DisplayMetrics;
import android.util.Log;

import org.briarproject.bramble.api.plugin.BluetoothConstants;
import org.briarproject.bramble.api.plugin.LanTcpConstants;
import org.briarproject.bramble.api.plugin.Plugin;
import org.briarproject.bramble.api.plugin.PluginManager;
import org.briarproject.bramble.api.plugin.TorConstants;
import org.briarproject.briar.BuildConfig;
import org.pulse.mesh.community.CommunityServerManager;
import org.pulse.mesh.net.PulseBluetoothTransport;
import org.pulse.mesh.net.PulseMeshCoordinator;
import org.pulse.mesh.net.PulseMultipathRouter;
import org.pulse.mesh.net.PulsePeerNode;
import org.pulse.mesh.net.PulseWifiDirectTransport;
import org.pulse.mesh.voice.PulseVoiceSessionManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Local-only sanitized diagnostics & crash persistence for Pulse.
 * Stores recent technical network/Bluetooth/audio events and the latest crash stack trace
 * strictly on-device (never includes private messages, contacts, author IDs, or keys).
 */
@Singleton
public class PulseDiagnosticsStore {

	private static final String TAG = "PulseDiag";
	public static final String GITHUB_ISSUES_URL = "https://github.com/YayanOG/Pulse/issues";
	private static final String EVENTS_FILE = "pulse_recent_events.log";
	private static final String CRASH_FILE = "pulse_last_crash.txt";
	private static final int MAX_RING_EVENTS = 120;
	private static final int MAX_CRASH_BYTES = 48 * 1024;
	private static final long FLUSH_DEBOUNCE_MS = 2_000L;

	private static final Object IO_LOCK = new Object();
	private static final Deque<String> memoryRing = new ArrayDeque<>(MAX_RING_EVENTS);
	private static final ScheduledExecutorService IO_SCHEDULER =
			Executors.newSingleThreadScheduledExecutor(r -> {
				Thread t = new Thread(r, "PulseDiagIO");
				t.setDaemon(true);
				return t;
			});
	@Nullable
	private static ScheduledFuture<?> pendingFlushFuture;
	@Nullable
	private static File pendingEventsFile;

	private static final Pattern MAC_PATTERN =
			Pattern.compile("(?i)\\b([0-9a-f]{2}:){5}[0-9a-f]{2}\\b");
	private static final Pattern IPV4_PATTERN =
			Pattern.compile("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b");
	private static final Pattern IPV6_PATTERN =
			Pattern.compile("(?i)(?:[0-9a-f]{1,4}:){3,7}[0-9a-f]{0,4}|[0-9a-f]{0,4}::[0-9a-f:]+");
	private static final Pattern HEX_ID_PATTERN =
			Pattern.compile("(?i)\\b[0-9a-f]{24,}\\b");
	private static final Pattern KEYED_SHORT_HEX_PATTERN =
			Pattern.compile("(?i)\\b(peer|node|nodeId|from|author|id|hash|tok)\\s*[:=]\\s*(?:0x)?[0-9a-f]{6,23}\\b");
	private static final Pattern SHORT_HEX_ID_PATTERN =
			Pattern.compile("(?i)\\b(?=[0-9a-f]*[a-f])(?=[0-9a-f]*\\d)[0-9a-f]{12,23}\\b");
	private static final Pattern PATH_USER_PATTERN =
			Pattern.compile("/data/(?:user/\\d+|data)/[^/\\s]+");

	@Nullable
	private final Application app;

	@Inject
	public PulseDiagnosticsStore(Application app) {
		this.app = app;
	}

	public static String sanitize(@Nullable String raw) {
		if (raw == null || raw.isEmpty()) return "";
		String s = MAC_PATTERN.matcher(raw).replaceAll("[MAC]");
		s = IPV4_PATTERN.matcher(s).replaceAll("[IP]");
		s = IPV6_PATTERN.matcher(s).replaceAll("[IP6]");
		s = HEX_ID_PATTERN.matcher(s).replaceAll("[ID]");
		s = KEYED_SHORT_HEX_PATTERN.matcher(s).replaceAll("$1=[ID]");
		s = SHORT_HEX_ID_PATTERN.matcher(s).replaceAll("[ID]");
		s = PATH_USER_PATTERN.matcher(s).replaceAll("/data/app/[PKG]");
		return s;
	}

	private static String utcTimestamp() {
		SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
		sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
		return sdf.format(new Date());
	}

	public static void recordEvent(@Nullable Context ctx, String category, String message) {
		if (ctx == null) return;
		recordEventToFile(new File(ctx.getFilesDir(), EVENTS_FILE), category, message);
	}

	public static void recordEventToFile(@Nullable File eventsFile, String category, String message) {
		String line = utcTimestamp() + " [" + sanitize(category) + "] " + sanitize(message);
		synchronized (IO_LOCK) {
			if (memoryRing.size() >= MAX_RING_EVENTS) {
				memoryRing.removeFirst();
			}
			memoryRing.addLast(line);
			if (eventsFile == null) return;
			pendingEventsFile = eventsFile;
			if (pendingFlushFuture == null || pendingFlushFuture.isDone()) {
				pendingFlushFuture = IO_SCHEDULER.schedule(
						PulseDiagnosticsStore::flushScheduledEvents,
						FLUSH_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
			}
		}
	}

	private static void flushScheduledEvents() {
		synchronized (IO_LOCK) {
			pendingFlushFuture = null;
			writeMemoryRingLocked(pendingEventsFile);
		}
	}

	public static void flushPendingEventsSync(@Nullable File eventsFile) {
		synchronized (IO_LOCK) {
			if (pendingFlushFuture != null) {
				pendingFlushFuture.cancel(false);
				pendingFlushFuture = null;
			}
			File target = eventsFile != null ? eventsFile : pendingEventsFile;
			writeMemoryRingLocked(target);
		}
	}

	private static void writeMemoryRingLocked(@Nullable File eventsFile) {
		if (eventsFile == null) return;
		try {
			if (eventsFile.getParentFile() != null && !eventsFile.getParentFile().exists()) {
				//noinspection ResultOfMethodCallIgnored
				eventsFile.getParentFile().mkdirs();
			}
			StringBuilder sb = new StringBuilder();
			for (String item : memoryRing) {
				sb.append(item).append('\n');
			}
			try (FileOutputStream fos = new FileOutputStream(eventsFile, false)) {
				fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
			}
		} catch (Throwable ignored) {
		}
	}

	public static String readRecentEvents(@Nullable Context ctx) {
		if (ctx == null) return "";
		return readRecentEventsFromFile(new File(ctx.getFilesDir(), EVENTS_FILE));
	}

	public static String readRecentEventsFromFile(@Nullable File eventsFile) {
		synchronized (IO_LOCK) {
			if (!memoryRing.isEmpty()) {
				StringBuilder sb = new StringBuilder();
				for (String item : memoryRing) {
					sb.append(item).append('\n');
				}
				return sb.toString().trim();
			}
			if (eventsFile == null || !eventsFile.exists()) return "";
			return readTextFile(eventsFile, MAX_CRASH_BYTES);
		}
	}

	public static void saveCrashReport(Context ctx, @Nullable Thread thread, @Nullable Throwable throwable) {
		try {
			File crashFile = new File(ctx.getFilesDir(), CRASH_FILE);
			File eventsFile = new File(ctx.getFilesDir(), EVENTS_FILE);
			flushPendingEventsSync(eventsFile);
			String report = buildCrashReportText(ctx, thread, throwable, eventsFile);
			saveCrashReportTextToFile(crashFile, report);
		} catch (Throwable t) {
			Log.w(TAG, "Failed saving local crash report: " + t.getMessage());
		}
	}

	public static void saveCrashReportTextToFile(File crashFile, String reportText) {
		synchronized (IO_LOCK) {
			try {
				if (crashFile.getParentFile() != null && !crashFile.getParentFile().exists()) {
					//noinspection ResultOfMethodCallIgnored
					crashFile.getParentFile().mkdirs();
				}
				String sanitized = sanitize(reportText);
				byte[] bytes = sanitized.getBytes(StandardCharsets.UTF_8);
				if (bytes.length > MAX_CRASH_BYTES) {
					bytes = Arrays.copyOf(bytes, MAX_CRASH_BYTES);
				}
				try (FileOutputStream fos = new FileOutputStream(crashFile, false)) {
					fos.write(bytes);
				}
			} catch (Throwable ignored) {
			}
		}
	}

	public static String buildCrashReportText(
			@Nullable Context ctx,
			@Nullable Thread thread,
			@Nullable Throwable throwable,
			@Nullable File eventsFile) {
		StringBuilder sb = new StringBuilder();
		sb.append("=== PULSE CRASH REPORT (LOCAL SANITIZED) ===\n");
		sb.append("TimeUTC: ").append(utcTimestamp()).append('\n');
		sb.append("Version: ").append(BuildConfig.VERSION_NAME)
				.append(" (code=").append(BuildConfig.VERSION_CODE)
				.append(", git=").append(BuildConfig.GitHash).append(")\n");
		sb.append("Package: ").append(BuildConfig.APPLICATION_ID).append('\n');
		sb.append("Device: ").append(Build.MANUFACTURER).append(' ')
				.append(Build.BRAND).append(' ').append(Build.MODEL).append('\n');
		sb.append("Android: ").append(Build.VERSION.RELEASE)
				.append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
		sb.append("ABIs: ").append(Arrays.toString(Build.SUPPORTED_ABIS)).append('\n');
		if (ctx != null) {
			try {
				DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
				sb.append("Display: ").append(dm.widthPixels).append('x')
						.append(dm.heightPixels).append(" @ ").append(dm.densityDpi)
						.append("dpi (scale=").append(dm.density).append(")\n");
			} catch (Throwable ignored) {
			}
		}
		if (thread != null) {
			sb.append("Thread: ").append(thread.getName()).append('\n');
		}
		sb.append("\n--- Stack Trace ---\n");
		if (throwable != null) {
			StringWriter sw = new StringWriter();
			PrintWriter pw = new PrintWriter(sw);
			throwable.printStackTrace(pw);
			pw.flush();
			sb.append(sanitize(sw.toString()));
		} else {
			sb.append("(No throwable provided)\n");
		}
		String events = readRecentEventsFromFile(eventsFile);
		if (!events.isEmpty()) {
			sb.append("\n--- Recent Technical Events (Sanitized) ---\n");
			sb.append(events).append('\n');
		}
		return sb.toString();
	}

	public static boolean hasLastCrashReport(@Nullable Context ctx) {
		if (ctx == null) return false;
		File f = new File(ctx.getFilesDir(), CRASH_FILE);
		return f.exists() && f.length() > 0;
	}

	public static String readLastCrashReport(@Nullable Context ctx) {
		if (ctx == null) return "";
		return readTextFile(new File(ctx.getFilesDir(), CRASH_FILE), MAX_CRASH_BYTES);
	}

	public static void clearLastCrashReport(@Nullable Context ctx) {
		if (ctx == null) return;
		synchronized (IO_LOCK) {
			File f = new File(ctx.getFilesDir(), CRASH_FILE);
			if (f.exists()) {
				//noinspection ResultOfMethodCallIgnored
				f.delete();
			}
		}
	}

	public static void clearAll(@Nullable Context ctx) {
		if (ctx == null) {
			clearAllFiles(null, null);
			return;
		}
		clearAllFiles(
				new File(ctx.getFilesDir(), EVENTS_FILE),
				new File(ctx.getFilesDir(), CRASH_FILE));
	}

	public static void clearAllFiles(@Nullable File eventsFile, @Nullable File crashFile) {
		synchronized (IO_LOCK) {
			if (pendingFlushFuture != null) {
				pendingFlushFuture.cancel(false);
				pendingFlushFuture = null;
			}
			pendingEventsFile = null;
			memoryRing.clear();
			if (eventsFile != null && eventsFile.exists()) {
				//noinspection ResultOfMethodCallIgnored
				eventsFile.delete();
			}
			if (crashFile != null && crashFile.exists()) {
				//noinspection ResultOfMethodCallIgnored
				crashFile.delete();
			}
		}
	}

	public String buildLiveDiagnosticsSummary(
			PluginManager pluginManager,
			PulseMeshCoordinator meshCoordinator,
			PulseMultipathRouter router,
			CommunityServerManager communityServerManager,
			PulseVoiceSessionManager voiceSessionManager) {
		StringBuilder sb = new StringBuilder();
		sb.append("=== PULSE DIAGNOSTICS ===\n");
		sb.append("Version: v").append(BuildConfig.VERSION_NAME)
				.append(" (").append(BuildConfig.VERSION_CODE).append(")\n");
		sb.append("Device: ").append(Build.MANUFACTURER).append(' ')
				.append(Build.MODEL).append(" · Android ").append(Build.VERSION.RELEASE)
				.append(" (API ").append(Build.VERSION.SDK_INT).append(")\n\n");

		sb.append("--- Bramble Transports ---\n");
		sb.append("Bluetooth: ").append(pluginStateLabel(pluginManager.getPlugin(BluetoothConstants.ID))).append('\n');
		sb.append("Wi-Fi LAN: ").append(pluginStateLabel(pluginManager.getPlugin(LanTcpConstants.ID))).append('\n');
		sb.append("Tor: ").append(pluginStateLabel(pluginManager.getPlugin(TorConstants.ID))).append('\n');

		PulseBluetoothTransport bt = meshCoordinator.getBluetoothTransport();
		PulseWifiDirectTransport wifi = meshCoordinator.getWifiDirectTransport();
		PulseMultipathRouter.MeshStatusSnapshot snap = router.getStatusSnapshot();
		CommunityServerManager.CommunityStats cs = communityServerManager.getStats();

		sb.append("\n--- Pulse Mesh & Radio ---\n");
		sb.append("BT Classic/BLE: ").append(bt.getStatusSummary()).append('\n');
		sb.append("Wi-Fi LAN/Direct: ").append(wifi.getStatusSummary()).append('\n');
		sb.append("Mesh Peers: ").append(snap.normalPhoneNodes).append(" phone · ")
				.append(snap.communityGatewayNodes).append(" base · link=").append(snap.linkSummary).append('\n');
		List<PulsePeerNode> peers = router.getConnectedPeers();
		for (int i = 0; i < peers.size(); i++) {
			PulsePeerNode p = peers.get(i);
			sb.append("  Peer[").append(i).append("]: link=").append(p.getLinkType())
					.append(", gateway=").append(p.hasInternetUplink())
					.append(", rtt=").append(p.getRttMs()).append("ms\n");
		}

		sb.append("\n--- Base Station & Internet ---\n");
		sb.append("Base Station: ").append(cs.baseStationEnabled ? "ACTIVE" : "OFF")
				.append(" · ShareInternet=").append(cs.shareInternetEnabled)
				.append(" · Uplink=").append(communityServerManager.hasSystemInternetUplink())
				.append(" · RelayAllowed=").append(communityServerManager.canRelayNow()).append('\n');

		sb.append("\n--- Audio & Opus Engine ---\n");
		sb.append("AudioEngine: ").append(voiceSessionManager.getAudioEngine().getDiagnosticSummary()).append('\n');
		sb.append("CallMode: ").append(voiceSessionManager.getCallMode())
				.append(" · State=").append(voiceSessionManager.getCallState()).append('\n');

		if (app != null) {
			String recent = readRecentEvents(app);
			if (!recent.isEmpty()) {
				sb.append("\n--- Recent Events ---\n").append(recent).append('\n');
			}
		}
		return sanitize(sb.toString());
	}

	private static String pluginStateLabel(@Nullable Plugin plugin) {
		return plugin == null ? "UNAVAILABLE" : plugin.getState().name();
	}

	public static String readTextFile(File file, int maxBytes) {
		if (!file.exists()) return "";
		StringBuilder sb = new StringBuilder();
		try (BufferedReader br = new BufferedReader(
				new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
			char[] buf = new char[2048];
			int total = 0;
			int n;
			while ((n = br.read(buf)) != -1 && total < maxBytes) {
				int take = Math.min(n, maxBytes - total);
				sb.append(buf, 0, take);
				total += take;
			}
		} catch (Throwable ignored) {
		}
		return sb.toString().trim();
	}
}
