package org.pulse.mesh.browser;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.switchmaterial.SwitchMaterial;

import org.briarproject.briar.R;
import org.briarproject.briar.android.activity.ActivityComponent;
import org.briarproject.briar.android.fragment.BaseFragment;
import org.briarproject.briar.android.navdrawer.NavDrawerActivity;
import org.briarproject.nullsafety.MethodsNotNullByDefault;
import org.briarproject.nullsafety.ParametersNotNullByDefault;
import org.pulse.mesh.community.CommunityServerManager;
import org.pulse.mesh.net.PulseDtnManager;
import org.pulse.mesh.net.PulseMultipathRouter;
import org.pulse.mesh.video.PulseHlsInterceptor;
import org.pulse.mesh.video.PulseLocalMediaServer;
import org.pulse.mesh.video.PulseSocialVideoGuard;
import org.pulse.mesh.video.PulseVideoEngine;
import org.pulse.mesh.video.PulseYouTubeExtractor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.annotation.Nullable;
import javax.inject.Inject;

import androidx.core.content.ContextCompat;

/**
 * Main "Pulse Red / Navegador" screen featuring:
 * - Live Mesh Network Monitor (normal phones vs community servers, link type, RAID speed, share toggle)
 * - Brave-style origin ad/tracker blocker with blocked counter and 3 bandwidth modes
 * - Adaptive YouTube (AV1/VP9/AVC1+Opus), Live TV HLS (.m3u8) SD selector & social autoplay blocker
 * - Offline DTN ("Mula de Datos") fallback queue
 */
@MethodsNotNullByDefault
@ParametersNotNullByDefault
public class PulseBrowserFragment extends BaseFragment
		implements PulseMultipathRouter.StatusListener {

	public static final String TAG = PulseBrowserFragment.class.getName();
	private static final int REQ_MESH_PERMISSIONS = 4401;

	@Inject
	PulseMultipathRouter router;
	@Inject
	CommunityServerManager communityServerManager;
	@Inject
	PulseShieldEngine shieldEngine;
	@Inject
	PulseVideoEngine videoEngine;
	@Inject
	PulseDtnManager dtnManager;

	private TextView tvMeshNodes;
	private TextView tvMeshLinkType;
	private TextView tvRaidSpeed;
	private TextView tvShieldCounter;
	private SwitchMaterial switchShareInternet;
	private EditText etBrowserUrl;
	private MaterialButton btnAdaptiveVideo;
	private ProgressBar progressBar;
	private WebView webView;
	private final ExecutorService bgExecutor = Executors.newCachedThreadPool();

	public static PulseBrowserFragment newInstance() {
		return new PulseBrowserFragment();
	}

	@Override
	public String getUniqueTag() {
		return TAG;
	}

	@Override
	public void injectFragment(ActivityComponent component) {
		component.inject(this);
	}

	@Nullable
	@Override
	public View onCreateView(LayoutInflater inflater,
			@Nullable ViewGroup container,
			@Nullable Bundle savedInstanceState) {
		return inflater.inflate(R.layout.fragment_pulse_browser, container, false);
	}

	@SuppressLint("SetJavaScriptEnabled")
	@Override
	public void onViewCreated(View view, @Nullable Bundle savedInstanceState) {
		super.onViewCreated(view, savedInstanceState);
		tvMeshNodes = view.findViewById(R.id.tvMeshNodes);
		tvMeshLinkType = view.findViewById(R.id.tvMeshLinkType);
		tvRaidSpeed = view.findViewById(R.id.tvRaidSpeed);
		tvShieldCounter = view.findViewById(R.id.tvShieldCounter);
		switchShareInternet = view.findViewById(R.id.switchShareInternet);
		etBrowserUrl = view.findViewById(R.id.etBrowserUrl);
		btnAdaptiveVideo = view.findViewById(R.id.btnAdaptiveVideo);
		progressBar = view.findViewById(R.id.browserProgress);
		webView = view.findViewById(R.id.pulseWebView);

		MaterialButton btnBaseStation = view.findViewById(R.id.btnOpenBaseStation);
		MaterialButton btnGo = view.findViewById(R.id.btnBrowserGo);
		ChipGroup chipGroup = view.findViewById(R.id.chipGroupShieldMode);

		switchShareInternet.setChecked(communityServerManager.isShareInternetEnabled());
		switchShareInternet.setOnCheckedChangeListener((btn, checked) -> {
			if (btn.isPressed()) {
				communityServerManager.setShareInternetEnabled(checked);
				if (checked) requestMeshPermissionsIfNeeded();
			}
		});

		btnBaseStation.setOnClickListener(v -> {
			if (getActivity() instanceof NavDrawerActivity) {
				((NavDrawerActivity) getActivity()).openCommunityServer();
			}
		});

		chipGroup.setOnCheckedStateChangeListener((group, checkedIds) -> {
			if (checkedIds.isEmpty()) return;
			int id = checkedIds.get(0);
			if (id == R.id.chipModeMeshSaver) {
				shieldEngine.setMode(PulseShieldEngine.ShieldMode.MESH_SAVER);
			} else if (id == R.id.chipModePureReader) {
				shieldEngine.setMode(PulseShieldEngine.ShieldMode.PURE_READER);
			} else {
				shieldEngine.setMode(PulseShieldEngine.ShieldMode.STANDARD);
			}
			String current = etBrowserUrl.getText().toString().trim();
			if (!current.isEmpty() && !current.startsWith("about:")) {
				navigateTo(current);
			}
		});

		btnGo.setOnClickListener(v -> navigateTo(etBrowserUrl.getText().toString()));
		etBrowserUrl.setOnEditorActionListener((v, actionId, event) -> {
			if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
				navigateTo(etBrowserUrl.getText().toString());
				return true;
			}
			return false;
		});

		btnAdaptiveVideo.setOnClickListener(v -> loadAdaptiveYouTubePlayer());

		configureWebView();
		updateShieldBadge();
		loadWelcomeHomePage();
		requestMeshPermissionsIfNeeded();
	}

	@SuppressLint("SetJavaScriptEnabled")
	private void configureWebView() {
		WebSettings s = webView.getSettings();
		s.setJavaScriptEnabled(true);
		s.setDomStorageEnabled(true);
		s.setMediaPlaybackRequiresUserGesture(true);
		s.setSupportZoom(true);
		s.setBuiltInZoomControls(true);
		s.setDisplayZoomControls(false);

		webView.setWebChromeClient(new WebChromeClient() {
			@Override
			public void onProgressChanged(WebView view, int newProgress) {
				if (!isAdded()) return;
				if (newProgress >= 100) {
					progressBar.setVisibility(View.GONE);
				} else {
					progressBar.setVisibility(View.VISIBLE);
					progressBar.setProgress(newProgress);
				}
			}
		});

		webView.setWebViewClient(new WebViewClient() {
			@Override
			public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
				String raw = request.getUrl().toString();
				String clean = shieldEngine.sanitizeUrl(raw);
				if (!clean.equals(raw)) {
					view.loadUrl(clean);
					return true;
				}
				return false;
			}

			@Override
			public void onPageFinished(WebView view, String url) {
				super.onPageFinished(view, url);
				if (!isAdded()) return;
				if (url != null && !url.startsWith("about:") && !url.startsWith("data:")) {
					etBrowserUrl.setText(url);
				}
				updateVideoActionVisibility(url);
				updateShieldBadge();
				if (url != null) {
					try {
						String host = android.net.Uri.parse(url).getHost();
						if (host != null && PulseSocialVideoGuard.isSocialFeedHost(host)) {
							view.evaluateJavascript(PulseSocialVideoGuard.buildGuardScript(), null);
						}
					} catch (Exception ignored) {
					}
				}
			}

			@Nullable
			@Override
			public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
				String url = request.getUrl().toString();
				boolean isMain = request.isForMainFrame();
				if (url.startsWith("about:") || url.startsWith("data:")
						|| url.startsWith("http://127.0.0.1")) {
					return super.shouldInterceptRequest(view, request);
				}

				String cleanUrl = shieldEngine.sanitizeUrl(url);
				if (shieldEngine.shouldBlockRequest(cleanUrl, isMain)) {
					runOnUiThreadUnlessDestroyed(() -> updateShieldBadge());
					return new WebResourceResponse("text/plain", "utf-8",
							new ByteArrayInputStream(new byte[0]));
				}

				if (shieldEngine.shouldDeferImage(cleanUrl, isMain, false)) {
					return new WebResourceResponse("image/svg+xml", "utf-8",
							new ByteArrayInputStream(
									PulseShieldEngine.createImagePlaceholderSvgBytes()));
				}

				// Route HLS (.m3u8) live TV playlists through local SD selector proxy
				if (PulseHlsInterceptor.isHlsPlaylistUrl(cleanUrl)) {
					try {
						PulseLocalMediaServer srv = videoEngine.getOrStartMediaServer();
						Map<String, String> headers = new HashMap<>(request.getRequestHeaders());
						PulseMultipathRouter.HttpFetchResult hlsRes =
								router.fetchUrl(cleanUrl, headers, false);
						String rawM3u8 = new String(hlsRes.readAllBytes(), StandardCharsets.UTF_8);
						String activeUrl = cleanUrl;
						if (PulseHlsInterceptor.isMasterPlaylist(rawM3u8)) {
							PulseHlsInterceptor.HlsVariant sd = PulseHlsInterceptor
									.selectLowestBitrateSdVariant(
											PulseHlsInterceptor.parseMasterVariants(rawM3u8, cleanUrl));
							if (sd != null) {
								activeUrl = sd.url;
								rawM3u8 = new String(
										router.fetchUrl(activeUrl, headers, false).readAllBytes(),
										StandardCharsets.UTF_8);
							}
						}
						String prefix = srv.buildProxyUrl("");
						// Use clean /proxy?token=...&url= base prefix
						String proxyPrefix = prefix.substring(0, prefix.indexOf("&url=") + 5);
						String rewritten = PulseHlsInterceptor.rewriteMediaPlaylist(
								rawM3u8, activeUrl, proxyPrefix);
						return new WebResourceResponse("application/vnd.apple.mpegurl", "utf-8",
								new ByteArrayInputStream(rewritten.getBytes(StandardCharsets.UTF_8)));
					} catch (IOException ignored) {
					}
				}

				// Pure Reader Mode (Brotli/Zstd + Jsoup)
				if (isMain && shieldEngine.getMode() == PulseShieldEngine.ShieldMode.PURE_READER) {
					try {
						Map<String, String> headers = new HashMap<>(request.getRequestHeaders());
						headers.put("Accept-Encoding", "br, zstd, gzip");
						PulseMultipathRouter.HttpFetchResult res = router.fetchUrl(cleanUrl, headers, false);
						byte[] raw = res.readAllBytes();
						byte[] decoded = PulseShieldEngine.decompressPayload(raw, res.contentEncoding);
						String html = PulseShieldEngine.extractPureReaderHtml(
								new String(decoded, StandardCharsets.UTF_8), cleanUrl);
						return new WebResourceResponse("text/html", "utf-8",
								new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)));
					} catch (IOException ignored) {
					}
				}

				// Route main-frame traffic through PulseMultipathRouter if mesh gateways are active
				if (!router.getInternetGateways().isEmpty()) {
					try {
						Map<String, String> headers = new HashMap<>(request.getRequestHeaders());
						PulseMultipathRouter.HttpFetchResult res =
								router.fetchUrl(cleanUrl, headers, true);
						return new WebResourceResponse(res.contentType, "utf-8", res.bodyStream);
					} catch (IOException ignored) {
					}
				}

				return super.shouldInterceptRequest(view, request);
			}
		});
	}

	private void navigateTo(String input) {
		String trimmed = input.trim();
		if (trimmed.isEmpty()) return;
		if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
			if (trimmed.contains(".") && !trimmed.contains(" ")) {
				trimmed = "https://" + trimmed;
			} else {
				trimmed = "https://duckduckgo.com/?q=" + android.net.Uri.encode(trimmed);
			}
		}
		String clean = shieldEngine.sanitizeUrl(trimmed);
		etBrowserUrl.setText(clean);
		updateVideoActionVisibility(clean);

		if (router.getInternetGateways().isEmpty()
				&& !communityServerManager.hasSystemInternetUplink()) {
			dtnManager.enqueueDeferredRequest(clean);
			Toast.makeText(requireContext(), R.string.pulse_dtn_queued, Toast.LENGTH_LONG).show();
			return;
		}
		webView.loadUrl(clean);
	}

	private void updateVideoActionVisibility(@Nullable String url) {
		if (!isAdded()) return;
		boolean isYt = PulseYouTubeExtractor.extractVideoId(url) != null;
		btnAdaptiveVideo.setVisibility(isYt ? View.VISIBLE : View.GONE);
	}

	private void loadAdaptiveYouTubePlayer() {
		String url = etBrowserUrl.getText().toString().trim();
		bgExecutor.execute(() -> {
			String html = videoEngine.tryBuildAdaptiveYouTubeHtml(url);
			runOnUiThreadUnlessDestroyed(() -> {
				if (html != null) {
					webView.loadDataWithBaseURL("http://127.0.0.1/", html,
							"text/html", "utf-8", null);
				}
			});
		});
	}

	private void loadWelcomeHomePage() {
		String html = "<!DOCTYPE html><html><head><meta charset='utf-8'>"
				+ "<meta name='viewport' content='width=device-width,initial-scale=1'>"
				+ "<style>body{font-family:sans-serif;background:#08111A;color:#E6F1F5;"
				+ "padding:20px;margin:0;} h2{color:#00E5A3;margin-top:0;}"
				+ ".card{background:#101E2B;border:1px solid #18364A;border-radius:12px;"
				+ "padding:14px;margin-bottom:12px;} b{color:#00B4D8;}</style></head><body>"
				+ "<h2>Pulse Red / Navegador Blindado</h2>"
				+ "<div class='card'><b>RAID Multipath Mesh:</b> Divide descargas en bloques "
				+ "paralelos por Bluetooth (64 KB) y Wi-Fi Direct Turbo (256-512 KB) con túneles TLS ciegos.</div>"
				+ "<div class='card'><b>Escudo Brave + Video Adaptativo:</b> Bloquea anuncios y rastreadores "
				+ "en origen. Prioriza AV1 / VP9 + Opus en YouTube y pista SD en TV en vivo (.m3u8).</div>"
				+ "<div class='card'><b>Mula de Datos DTN:</b> Si no hay internet en ruta, cifra y guarda "
				+ "peticiones para sincronizar al cruzarse con otros nodos Pulse.</div>"
				+ "</body></html>";
		webView.loadDataWithBaseURL("about:blank", html, "text/html", "utf-8", null);
	}

	private void updateShieldBadge() {
		if (!isAdded()) return;
		tvShieldCounter.setText(getString(R.string.pulse_shield_blocked,
				shieldEngine.getBlockedCount()));
	}

	@Override
	public void onStart() {
		super.onStart();
		requireActivity().setTitle(R.string.pulse_browser_title);
		router.addStatusListener(this);
	}

	@Override
	public void onStop() {
		super.onStop();
		router.removeStatusListener(this);
	}

	@Override
	public void onDestroyView() {
		super.onDestroyView();
		webView.destroy();
	}

	@Override
	public void onMeshStatusChanged(PulseMultipathRouter.MeshStatusSnapshot snap) {
		runOnUiThreadUnlessDestroyed(() -> {
			if (!isAdded()) return;
			tvMeshNodes.setText(getString(R.string.pulse_monitor_nodes,
					snap.normalPhoneNodes, snap.communityGatewayNodes));
			if (snap.linkSummary == PulseMultipathRouter.ActiveLinkSummary.WIFI_DIRECT_TURBO) {
				tvMeshLinkType.setText(R.string.pulse_monitor_link_wifi);
			} else if (snap.linkSummary == PulseMultipathRouter.ActiveLinkSummary.BLUETOOTH_ONLY) {
				tvMeshLinkType.setText(R.string.pulse_monitor_link_bt);
			} else {
				tvMeshLinkType.setText(R.string.pulse_monitor_link_none);
			}
			String speedStr = snap.combinedThroughputBps > 0
					? Formatter.formatShortFileSize(requireContext(), snap.combinedThroughputBps / 8) + "/s"
					: (snap.dtnPendingCount > 0
					? getString(R.string.pulse_dtn_pending, snap.dtnPendingCount)
					: "0 KB/s");
			tvRaidSpeed.setText(getString(R.string.pulse_monitor_speed, speedStr));
			if (switchShareInternet.isChecked() != snap.shareInternetEnabled) {
				switchShareInternet.setChecked(snap.shareInternetEnabled);
			}
		});
	}

	private void requestMeshPermissionsIfNeeded() {
		if (!isAdded()) return;
		List<String> needed = new ArrayList<>();
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
			addIfMissing(needed, Manifest.permission.BLUETOOTH_SCAN);
			addIfMissing(needed, Manifest.permission.BLUETOOTH_CONNECT);
			addIfMissing(needed, Manifest.permission.BLUETOOTH_ADVERTISE);
		}
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
			addIfMissing(needed, Manifest.permission.NEARBY_WIFI_DEVICES);
		}
		if (!needed.isEmpty()) {
			requestPermissions(needed.toArray(new String[0]), REQ_MESH_PERMISSIONS);
		}
	}

	private void addIfMissing(List<String> needed, String permission) {
		if (ContextCompat.checkSelfPermission(requireContext(), permission)
				!= PackageManager.PERMISSION_GRANTED) {
			needed.add(permission);
		}
	}
}
