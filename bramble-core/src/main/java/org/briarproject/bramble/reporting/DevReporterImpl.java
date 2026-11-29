package org.briarproject.bramble.reporting;

import org.briarproject.bramble.api.crypto.CryptoComponent;
import org.briarproject.bramble.api.event.Event;
import org.briarproject.bramble.api.event.EventListener;
import org.briarproject.bramble.api.lifecycle.IoExecutor;
import org.briarproject.bramble.api.reporting.DevConfig;
import org.briarproject.bramble.api.reporting.DevReporter;
import org.briarproject.nullsafety.NotNullByDefault;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.concurrent.Executor;
import java.util.logging.Logger;

import javax.annotation.concurrent.Immutable;
import javax.inject.Inject;
import javax.net.SocketFactory;

import static java.util.logging.Logger.getLogger;

/**
 * Disabled in Pulse: never encrypts or uploads telemetry/crash reports
 * to Briar Project's hidden service. Any stale pending report files are cleared locally.
 */
@Immutable
@NotNullByDefault
class DevReporterImpl implements DevReporter, EventListener {

	private static final Logger LOG = getLogger(DevReporterImpl.class.getName());

	private final DevConfig devConfig;

	@Inject
	DevReporterImpl(@IoExecutor Executor ioExecutor, CryptoComponent crypto,
			DevConfig devConfig, SocketFactory torSocketFactory) {
		this.devConfig = devConfig;
	}

	@Override
	public void encryptReportToFile(File reportDir, String filename,
			String report) throws FileNotFoundException {
		LOG.info("Report upload disabled in Pulse; skipping local report encryption");
	}

	@Override
	public void eventOccurred(Event e) {
		// Disabled in Pulse: never send reports over Tor when TransportActiveEvent arrives.
	}

	@Override
	public int sendReports() {
		File reportDir = devConfig.getReportDir();
		File[] reports = reportDir.listFiles();
		if (reports != null) {
			for (File f : reports) {
				// Clean up any legacy stale Briar report files locally without uploading
				//noinspection ResultOfMethodCallIgnored
				f.delete();
			}
		}
		return 0;
	}
}
