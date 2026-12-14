package org.pulse.mesh.browser;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.format.Formatter;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;
import com.google.android.material.switchmaterial.SwitchMaterial;

import org.briarproject.briar.R;
import org.briarproject.briar.android.activity.ActivityComponent;
import org.briarproject.briar.android.fragment.BaseFragment;
import org.briarproject.briar.android.navdrawer.NavDrawerActivity;
import org.briarproject.nullsafety.MethodsNotNullByDefault;
import org.briarproject.nullsafety.ParametersNotNullByDefault;
import org.pulse.mesh.community.CommunityServerManager;
import org.pulse.mesh.net.AdGuardDnsResolver;
import org.pulse.mesh.net.PulseDtnManager;
import org.pulse.mesh.net.PulseMeshCoordinator;
import org.pulse.mesh.net.PulseMultipathRouter;
import org.pulse.mesh.video.PulseHlsInterceptor;
import org.pulse.mesh.video.PulseLocalMediaServer;
import org.pulse.mesh.video.PulseSocialVideoGuard;
import org.pulse.mesh.video.PulseVideoEngine;
import org.pulse.mesh.video.PulseYouTubeExtractor;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import javax.annotation.Nullable;
import javax.inject.Inject;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

/**
 * Main "Pulse Red / Navegador" screen v1.1.0 featuring:
 * - Live Mesh Network Monitor (normal phones vs community servers, link type, RAID speed, share toggle)
 * - Persistent Multiplexed Loopback Proxy (127.0.0.1) via androidx.webkit.ProxyController
 *   with Classic EDR RFCOMM priority, Deflate tunnel compression, HTTP Keep-Alive & local disk cache
 * - 3-Layer Ad/Tracker Shield: AdGuard DNS + 10,700+ local domains + cosmetic CSS/JS
 * - Local Bookmarks / Favorites bar + Offline WebArchive (.mht) saving (zero background traffic)
 * - Rotation-safe WebView & HTML5 Fullscreen video preservation (never reloads or returns to home)
 */
@MethodsNotNullByDefault
@ParametersNotNullByDefault
public class PulseBrowserFragment extends BaseFragment
		implements PulseMultipathRouter.StatusListener, PulseShieldEngine.ShieldListener {

	public static final String TAG = PulseBrowserFragment.class.getName();
	private static final String LOG_TAG = "PulseBrowser";
	private static final int REQ_MESH_PERMISSIONS = 4401;
	private static final String STATE_WEBVIEW = "pulse_wv_state";
	private static final String STATE_URL = "pulse_wv_url";
	private static final String STATE_TITLE = "pulse_wv_title";

	@Inject
	PulseMultipathRouter router;
	@Inject
	CommunityServerManager communityServerManager;
	@Inject
	PulseMeshCoordinator meshCoordinator;
	@Inject
	PulseShieldEngine shieldEngine;
	@Inject
	AdGuardDnsResolver adGuardDnsResolver;
	@Inject
	PulseLocalHttpProxy localHttpProxy;
	@Inject
	PulseVideoEngine videoEngine;
	@Inject
	PulseDtnManager dtnManager;
	@Inject
	PulseBookmarkManager bookmarkManager;

	private TextView tvMeshNodes;
	private TextView tvMeshLinkType;
	private TextView tvRaidSpeed;
	private TextView tvShieldCounter;
	private SwitchMaterial switchShareInternet;
	private EditText etBrowserUrl;
	private View cardMeshMonitor;
	private View barBrowserNav;
	private View rowBrowserModes;
	private View rowBrowserFavorites;
	private ChipGroup chipGroupFavorites;
	private MaterialButton btnBack;
	private MaterialButton btnForward;
	private MaterialButton btnReload;
	private MaterialButton btnBookmark;
	private MaterialButton btnBookmarks;
	private MaterialButton btnFullscreen;
	private MaterialButton btnAdaptiveVideo;
	private Chip chipAdGuardDns;
	private ProgressBar progressBar;
	private WebView webView;
	private FrameLayout fullscreenVideoContainer;
	private MaterialCardView btnExitFullscreenFloating;
	@Nullable
	private View customVideoView;
	@Nullable
	private WebChromeClient.CustomViewCallback customVideoCallback;
	private boolean isFullscreen = false;
	private boolean adaptiveVideoWasVisible = false;
	@Nullable
	private volatile String currentMainPageHost;
	@Nullable
	private volatile String currentPageUrl;
	@Nullable
	private volatile String currentPageTitle;

	private final ExecutorService bgExecutor = new ThreadPoolExecutor(
			1, 8, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(),
			r -> {
				Thread t = new Thread(r, "PulseBrowserBg");
				t.setDaemon(true);
				return t;
			},
			new ThreadPoolExecutor.CallerRunsPolicy());

	private final OnBackPressedCallback webViewBackCallback = new OnBackPressedCallback(false) {
		@Override
		public void handleOnBackPressed() {
			if (customVideoView != null || (isFullscreen && (webView == null || !webView.canGoBack()))) {
				exitFullscreen();
			} else if (webView != null && webView.canGoBack()) {
				webView.goBack();
			} else {
				setEnabled(false);
				if (isAdded()) {
					requireActivity().getOnBackPressedDispatcher().onBackPressed();
				}
			}
		}
	};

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
		cardMeshMonitor = view.findViewById(R.id.cardMeshMonitor);
		barBrowserNav = view.findViewById(R.id.barBrowserNav);
		rowBrowserModes = view.findViewById(R.id.rowBrowserModes);
		rowBrowserFavorites = view.findViewById(R.id.rowBrowserFavorites);
		chipGroupFavorites = view.findViewById(R.id.chipGroupFavorites);
		tvMeshNodes = view.findViewById(R.id.tvMeshNodes);
		tvMeshLinkType = view.findViewById(R.id.tvMeshLinkType);
		tvRaidSpeed = view.findViewById(R.id.tvRaidSpeed);
		tvShieldCounter = view.findViewById(R.id.tvShieldCounter);
		switchShareInternet = view.findViewById(R.id.switchShareInternet);
		etBrowserUrl = view.findViewById(R.id.etBrowserUrl);
		btnBack = view.findViewById(R.id.btnBrowserBack);
		btnForward = view.findViewById(R.id.btnBrowserForward);
		btnReload = view.findViewById(R.id.btnBrowserReload);
		btnBookmark = view.findViewById(R.id.btnBrowserBookmark);
		btnBookmarks = view.findViewById(R.id.btnBrowserBookmarks);
		btnFullscreen = view.findViewById(R.id.btnBrowserFullscreen);
		btnAdaptiveVideo = view.findViewById(R.id.btnAdaptiveVideo);
		chipAdGuardDns = view.findViewById(R.id.chipAdGuardDns);
		progressBar = view.findViewById(R.id.browserProgress);
		webView = view.findViewById(R.id.pulseWebView);
		fullscreenVideoContainer = view.findViewById(R.id.fullscreenVideoContainer);
		btnExitFullscreenFloating = view.findViewById(R.id.btnExitFullscreenFloating);

		MaterialButton btnBaseStation = view.findViewById(R.id.btnOpenBaseStation);
		MaterialButton btnGo = view.findViewById(R.id.btnBrowserGo);
		ChipGroup chipGroup = view.findViewById(R.id.chipGroupShieldMode);

		requireActivity().getOnBackPressedDispatcher()
				.addCallback(getViewLifecycleOwner(), webViewBackCallback);

		// Restore active mode selection
		PulseShieldEngine.ShieldMode currentMode = shieldEngine.getMode();
		if (currentMode == PulseShieldEngine.ShieldMode.MESH_SAVER) {
			chipGroup.check(R.id.chipModeMeshSaver);
		} else if (currentMode == PulseShieldEngine.ShieldMode.PURE_READER) {
			chipGroup.check(R.id.chipModePureReader);
		} else {
			chipGroup.check(R.id.chipModeStandard);
		}

		chipAdGuardDns.setChecked(adGuardDnsResolver.isEnabled());
		chipAdGuardDns.setOnCheckedChangeListener((btn, isChecked) -> {
			if (btn.isPressed()) {
				adGuardDnsResolver.setEnabled(isChecked);
			}
		});

		switchShareInternet.setChecked(communityServerManager.isShareInternetEnabled());
		switchShareInternet.setOnCheckedChangeListener((btn, checked) -> {
			if (btn.isPressed()) {
				communityServerManager.setShareInternetEnabled(checked);
				if (checked) requestMeshPermissionsIfNeeded();
				meshCoordinator.refreshTransports();
			}
		});

		btnBaseStation.setOnClickListener(v -> {
			if (getActivity() instanceof NavDrawerActivity) {
				((NavDrawerActivity) getActivity()).openCommunityServer();
			}
		});

		btnBack.setOnClickListener(v -> {
			if (webView.canGoBack()) webView.goBack();
		});
		btnForward.setOnClickListener(v -> {
			if (webView.canGoForward()) webView.goForward();
		});
		btnReload.setOnClickListener(v -> {
			String cur = etBrowserUrl.getText().toString().trim();
			if (!cur.isEmpty() && !cur.startsWith("about:")) {
				webView.clearCache(false);
				navigateTo(cur);
			} else {
				webView.reload();
			}
		});

		btnBookmark.setOnClickListener(v -> toggleCurrentBookmark());
		btnBookmarks.setOnClickListener(v -> showBookmarksDialog());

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
				webView.clearCache(true);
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
		btnFullscreen.setOnClickListener(v -> enterFullscreen(false));
		configureDraggableExitFullscreenButton();

		configureLocalLoopbackProxy();
		configureWebView();

		boolean restored = false;
		if (savedInstanceState != null) {
			Bundle wvBundle = savedInstanceState.getBundle(STATE_WEBVIEW);
			String savedUrl = savedInstanceState.getString(STATE_URL);
			currentPageTitle = savedInstanceState.getString(STATE_TITLE);
			if (wvBundle != null && webView.restoreState(wvBundle) != null) {
				restored = true;
				if (savedUrl != null && !savedUrl.startsWith("about:")) {
					currentPageUrl = savedUrl;
					etBrowserUrl.setText(savedUrl);
					currentMainPageHost = PulseShieldEngine.extractHost(savedUrl);
				}
			}
		}
		if (!restored) {
			loadWelcomeHomePage();
		}

		updateNavButtons();
		updateBookmarkStar();
		refreshQuickFavoritesBar();
		updateShieldBadge();
		requestMeshPermissionsIfNeeded();
	}

	@Override
	public void onSaveInstanceState(@NonNull Bundle outState) {
		super.onSaveInstanceState(outState);
		if (webView != null) {
			try {
				Bundle wvState = new Bundle();
				webView.saveState(wvState);
				android.os.Parcel parcel = android.os.Parcel.obtain();
				try {
					parcel.writeBundle(wvState);
					if (parcel.dataSize() < 128 * 1024) {
						outState.putBundle(STATE_WEBVIEW, wvState);
					}
				} finally {
					parcel.recycle();
				}
			} catch (Throwable ignored) {
			}
			if (currentPageUrl != null) {
				outState.putString(STATE_URL, currentPageUrl);
			}
			if (currentPageTitle != null) {
				outState.putString(STATE_TITLE, currentPageTitle);
			}
		}
	}

	@Override
	public void onConfigurationChanged(@NonNull Configuration newConfig) {
		super.onConfigurationChanged(newConfig);
		// Keep WebView instance, page URL, video playback and fullscreen intact across rotation!
		if (isFullscreen || customVideoView != null) {
			hideSystemBars();
			btnExitFullscreenFloating.post(this::clampFloatingExitButton);
		}
	}

	private void configureLocalLoopbackProxy() {
		try {
			int port = localHttpProxy.startIfNeeded();
			if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
				ProxyConfig proxyConfig = new ProxyConfig.Builder()
						.addProxyRule("127.0.0.1:" + port)
						.addBypassRule("127.0.0.1")
						.addBypassRule("localhost")
						.addBypassRule("<local>")
						.build();
				ProxyController.getInstance().setProxyOverride(
						proxyConfig,
						Runnable::run,
						() -> Log.i(LOG_TAG, "WebView ProxyController bound to 127.0.0.1:" + port));
			}
		} catch (Throwable e) {
			Log.w(LOG_TAG, "Failed to bind WebView ProxyController: " + e.getMessage());
		}
	}

	@SuppressLint("SetJavaScriptEnabled")
	private void configureWebView() {
		WebSettings s = webView.getSettings();
		s.setJavaScriptEnabled(true);
		s.setDomStorageEnabled(true);
		s.setDatabaseEnabled(true);
		s.setMediaPlaybackRequiresUserGesture(true);
		s.setSupportZoom(true);
		s.setBuiltInZoomControls(true);
		s.setDisplayZoomControls(false);
		s.setCacheMode(WebSettings.LOAD_DEFAULT);
		s.setAllowFileAccess(false);
		s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
		CookieManager.getInstance().setAcceptCookie(true);
		CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false);

		webView.setWebChromeClient(new WebChromeClient() {
			@Override
			public void onReceivedTitle(WebView view, String title) {
				super.onReceivedTitle(view, title);
				if (title != null && !title.trim().isEmpty()) {
					currentPageTitle = title.trim();
				}
			}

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

			@Override
			public void onShowCustomView(View view, CustomViewCallback callback) {
				if (!isAdded()) {
					if (callback != null) callback.onCustomViewHidden();
					return;
				}
				if (customVideoView != null) {
					if (callback != null) callback.onCustomViewHidden();
					return;
				}
				customVideoView = view;
				customVideoCallback = callback;
				fullscreenVideoContainer.removeAllViews();
				fullscreenVideoContainer.addView(view, new FrameLayout.LayoutParams(
						ViewGroup.LayoutParams.MATCH_PARENT,
						ViewGroup.LayoutParams.MATCH_PARENT));
				fullscreenVideoContainer.setVisibility(View.VISIBLE);
				enterFullscreen(true);
			}

			@Override
			public void onHideCustomView() {
				if (customVideoView == null) return;
				fullscreenVideoContainer.removeView(customVideoView);
				fullscreenVideoContainer.setVisibility(View.GONE);
				customVideoView = null;
				CustomViewCallback cb = customVideoCallback;
				customVideoCallback = null;
				if (cb != null) cb.onCustomViewHidden();
				if (isFullscreen) {
					exitFullscreen();
				}
			}
		});

		webView.setWebViewClient(new WebViewClient() {
			@Override
			public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
				String raw = request.getUrl().toString();
				if (!raw.startsWith("http://") && !raw.startsWith("https://")) {
					return true;
				}
				webView.getSettings().setAllowFileAccess(false);
				String clean = shieldEngine.sanitizeUrl(raw);
				if (shieldEngine.shouldBlockRequest(clean, currentMainPageHost, true)) {
					updateShieldBadge();
					return true;
				}
				if (!clean.equals(raw)) {
					view.loadUrl(clean);
					return true;
				}
				return false;
			}

			@Override
			public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
				super.doUpdateVisitedHistory(view, url, isReload);
				if (!isAdded()) return;
				if (url != null && !url.startsWith("about:") && !url.startsWith("data:")
						&& !url.startsWith("http://127.0.0.1") && !url.startsWith("file://")) {
					currentPageUrl = url;
					etBrowserUrl.setText(url);
					currentMainPageHost = PulseShieldEngine.extractHost(url);
				}
				updateNavButtons();
				updateBookmarkStar();
				updateVideoActionVisibility(url);
			}

			@Override
			public void onPageCommitVisible(WebView view, String url) {
				super.onPageCommitVisible(view, url);
				if (!isAdded()) return;
				injectShieldAndModeScripts(view, url);
				updateNavButtons();
				updateBookmarkStar();
				updateShieldBadge();
			}

			@Override
			public void onPageFinished(WebView view, String url) {
				super.onPageFinished(view, url);
				if (!isAdded()) return;
				if (url != null && !url.startsWith("about:") && !url.startsWith("data:")
						&& !url.startsWith("http://127.0.0.1") && !url.startsWith("file://")) {
					currentPageUrl = url;
					etBrowserUrl.setText(url);
					currentMainPageHost = PulseShieldEngine.extractHost(url);
				}
				if (view.getTitle() != null && !view.getTitle().trim().isEmpty()) {
					currentPageTitle = view.getTitle().trim();
				}
				injectShieldAndModeScripts(view, url);
				updateNavButtons();
				updateBookmarkStar();
				updateVideoActionVisibility(url);
				updateShieldBadge();
			}

			@Nullable
			@Override
			public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
				String url = request.getUrl().toString();
				boolean isMain = request.isForMainFrame();
				if (url.startsWith("about:") || url.startsWith("data:")
						|| url.startsWith("file://")
						|| url.startsWith("http://127.0.0.1") || url.startsWith("http://localhost")) {
					return super.shouldInterceptRequest(view, request);
				}

				Map<String, String> reqHeaders = request.getRequestHeaders();
				String acceptHeader = reqHeaders != null ? reqHeaders.get("Accept") : null;
				if (acceptHeader == null && reqHeaders != null) {
					acceptHeader = reqHeaders.get("accept");
				}

				String cleanUrl = shieldEngine.sanitizeUrl(url);
				if (isMain) {
					currentMainPageHost = PulseShieldEngine.extractHost(cleanUrl);
				}

				if (shieldEngine.shouldBlockRequest(cleanUrl, currentMainPageHost, isMain)) {
					return shieldEngine.createBlockedResponse(cleanUrl, acceptHeader);
				}

				if (shieldEngine.shouldBlockHeavyMediaInMeshSaver(cleanUrl, acceptHeader, isMain)) {
					return shieldEngine.createBlockedResponse(cleanUrl, "text/plain");
				}
				if (cleanUrl.contains(PulseShieldEngine.MESH_LOAD_IMG_PARAM)) {
					shieldEngine.allowSingleImage(cleanUrl);
				} else if (shieldEngine.shouldDeferImage(cleanUrl, acceptHeader, isMain, false)) {
					Map<String, String> svgHeaders = new HashMap<>();
					svgHeaders.put("Cache-Control", "no-store, no-cache, must-revalidate");
					svgHeaders.put("Access-Control-Allow-Origin", "*");
					return new WebResourceResponse("image/svg+xml", "utf-8", 200, "OK",
							svgHeaders,
							new ByteArrayInputStream(PulseShieldEngine.createImagePlaceholderSvgBytes()));
				}

				if (PulseHlsInterceptor.isHlsPlaylistUrl(cleanUrl)) {
					try {
						PulseLocalMediaServer srv = videoEngine.getOrStartMediaServer();
						Map<String, String> headers = reqHeaders != null
								? new HashMap<>(reqHeaders) : new HashMap<>();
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
						String proxyPrefix = prefix.substring(0, prefix.indexOf("&url=") + 5);
						String rewritten = PulseHlsInterceptor.rewriteMediaPlaylist(
								rawM3u8, activeUrl, proxyPrefix);
						return new WebResourceResponse("application/vnd.apple.mpegurl", "utf-8",
								new ByteArrayInputStream(rewritten.getBytes(StandardCharsets.UTF_8)));
					} catch (IOException ignored) {
					}
				}

				if (isMain && shieldEngine.getMode() == PulseShieldEngine.ShieldMode.PURE_READER) {
					try {
						Map<String, String> headers = reqHeaders != null
								? new HashMap<>(reqHeaders) : new HashMap<>();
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

				return super.shouldInterceptRequest(view, request);
			}
		});
	}

	private @Nullable String getActiveNavigableUrl() {
		String candidate = currentPageUrl;
		if ((candidate == null || candidate.isEmpty()) && etBrowserUrl != null) {
			candidate = etBrowserUrl.getText().toString().trim();
		}
		if (candidate == null) return null;
		candidate = candidate.trim();
		if (candidate.startsWith("http://") || candidate.startsWith("https://")) {
			return candidate;
		}
		return null;
	}

	private void toggleCurrentBookmark() {
		String url = getActiveNavigableUrl();
		if (url == null) {
			Toast.makeText(requireContext(), R.string.pulse_bookmark_invalid_url, Toast.LENGTH_SHORT).show();
			return;
		}
		if (bookmarkManager.isBookmarked(url)) {
			bookmarkManager.removeBookmark(url);
			updateBookmarkStar();
			refreshQuickFavoritesBar();
			Toast.makeText(requireContext(), R.string.pulse_bookmark_removed, Toast.LENGTH_SHORT).show();
		} else {
			String title = currentPageTitle != null && !currentPageTitle.isEmpty()
					? currentPageTitle : url;
			bookmarkManager.addOrUpdateBookmark(title, url);
			updateBookmarkStar();
			refreshQuickFavoritesBar();
			Snackbar.make(webView, R.string.pulse_bookmark_added, Snackbar.LENGTH_LONG)
					.setAction(R.string.pulse_bookmark_save_offline, v -> saveCurrentPageOffline(url, title))
					.show();
		}
	}

	private void saveCurrentPageOffline(String url, @Nullable String title) {
		if (!isAdded() || webView == null) return;
		File target = bookmarkManager.createTargetArchiveFile(url);
		webView.saveWebArchive(target.getAbsolutePath(), false, savedPath -> {
			if (!isAdded()) return;
			if (savedPath != null && new File(savedPath).exists()) {
				long bytes = new File(savedPath).length();
				bookmarkManager.attachOfflineArchive(title, url, savedPath, bytes);
				refreshQuickFavoritesBar();
				String sizeStr = Formatter.formatShortFileSize(requireContext(), bytes);
				Toast.makeText(requireContext(),
						getString(R.string.pulse_bookmark_offline_saved, sizeStr),
						Toast.LENGTH_LONG).show();
			} else {
				Toast.makeText(requireContext(), R.string.pulse_bookmark_offline_error,
						Toast.LENGTH_SHORT).show();
			}
		});
	}

	private void updateBookmarkStar() {
		if (!isAdded() || btnBookmark == null) return;
		String url = getActiveNavigableUrl();
		boolean saved = url != null && bookmarkManager.isBookmarked(url);
		btnBookmark.setText(saved ? "★" : "☆");
	}

	private void refreshQuickFavoritesBar() {
		if (!isAdded() || rowBrowserFavorites == null || chipGroupFavorites == null) return;
		List<PulseBookmarkManager.BookmarkItem> list = bookmarkManager.getBookmarks();
		chipGroupFavorites.removeAllViews();
		if (list.isEmpty()) {
			rowBrowserFavorites.setVisibility(View.GONE);
			return;
		}
		rowBrowserFavorites.setVisibility(isFullscreen ? View.GONE : View.VISIBLE);
		int count = Math.min(8, list.size());
		for (int i = 0; i < count; i++) {
			PulseBookmarkManager.BookmarkItem item = list.get(i);
			Chip chip = new Chip(requireContext());
			String label = item.title;
			if (label.length() > 22) label = label.substring(0, 21) + "…";
			if (item.offlineArchivePath != null && new File(item.offlineArchivePath).exists()) {
				label = "📥 " + label;
			}
			chip.setText(label);
			chip.setTextSize(11f);
			chip.setOnClickListener(v -> openBookmarkSmart(item));
			chip.setOnLongClickListener(v -> {
				showBookmarkItemActions(item);
				return true;
			});
			chipGroupFavorites.addView(chip);
		}
	}

	private void openBookmarkSmart(PulseBookmarkManager.BookmarkItem item) {
		boolean hasNet = !router.getInternetGateways().isEmpty()
				|| communityServerManager.hasSystemInternetUplink();
		if (!hasNet && item.offlineArchivePath != null) {
			openOfflineArchive(item);
		} else {
			navigateTo(item.url);
		}
	}

	private void openOfflineArchive(PulseBookmarkManager.BookmarkItem item) {
		if (item.offlineArchivePath == null) return;
		File f = new File(item.offlineArchivePath);
		if (!f.exists() || !bookmarkManager.isInternalOfflineArchive(f)) {
			Toast.makeText(requireContext(), R.string.pulse_bookmark_offline_missing,
					Toast.LENGTH_SHORT).show();
			return;
		}
		webView.getSettings().setAllowFileAccess(true);
		currentPageUrl = item.url;
		currentPageTitle = item.title;
		etBrowserUrl.setText(item.url);
		webView.loadUrl("file://" + f.getAbsolutePath());
		updateBookmarkStar();
	}

	private void showBookmarksDialog() {
		List<PulseBookmarkManager.BookmarkItem> list = bookmarkManager.getBookmarks();
		String activeUrl = getActiveNavigableUrl();
		if (list.isEmpty() && activeUrl == null) {
			Toast.makeText(requireContext(), R.string.pulse_bookmarks_empty, Toast.LENGTH_SHORT).show();
			return;
		}
		List<String> labels = new ArrayList<>();
		final boolean hasSaveCurrentOption = activeUrl != null;
		if (hasSaveCurrentOption) {
			labels.add("📥 " + getString(R.string.pulse_bookmark_save_current_offline));
		}
		for (PulseBookmarkManager.BookmarkItem item : list) {
			String suffix = "";
			if (item.offlineArchivePath != null && new File(item.offlineArchivePath).exists()) {
				suffix = " [Offline " + Formatter.formatShortFileSize(
						requireContext(), new File(item.offlineArchivePath).length()) + "]";
			}
			labels.add("★ " + item.title + suffix);
		}
		new MaterialAlertDialogBuilder(requireContext())
				.setTitle(R.string.pulse_bookmarks_title)
				.setItems(labels.toArray(new String[0]), (d, which) -> {
					if (hasSaveCurrentOption && which == 0) {
						saveCurrentPageOffline(activeUrl, currentPageTitle);
						return;
					}
					int idx = hasSaveCurrentOption ? which - 1 : which;
					if (idx >= 0 && idx < list.size()) {
						showBookmarkItemActions(list.get(idx));
					}
				})
				.setNegativeButton(android.R.string.cancel, null)
				.show();
	}

	private void showBookmarkItemActions(PulseBookmarkManager.BookmarkItem item) {
		List<String> actions = new ArrayList<>();
		actions.add(getString(R.string.pulse_bookmark_open_online));
		boolean hasOffline = item.offlineArchivePath != null
				&& new File(item.offlineArchivePath).exists();
		if (hasOffline) {
			actions.add(getString(R.string.pulse_bookmark_open_offline));
		}
		String activeUrl = getActiveNavigableUrl();
		if (item.url.equals(activeUrl)) {
			actions.add(getString(R.string.pulse_bookmark_save_offline));
		}
		actions.add(getString(R.string.pulse_bookmark_delete));

		new MaterialAlertDialogBuilder(requireContext())
				.setTitle(item.title)
				.setItems(actions.toArray(new String[0]), (d, which) -> {
					String picked = actions.get(which);
					if (picked.equals(getString(R.string.pulse_bookmark_open_online))) {
						navigateTo(item.url);
					} else if (picked.equals(getString(R.string.pulse_bookmark_open_offline))) {
						openOfflineArchive(item);
					} else if (picked.equals(getString(R.string.pulse_bookmark_save_offline))) {
						saveCurrentPageOffline(item.url, currentPageTitle);
					} else if (picked.equals(getString(R.string.pulse_bookmark_delete))) {
						bookmarkManager.removeBookmark(item.url);
						updateBookmarkStar();
						refreshQuickFavoritesBar();
					}
				})
				.show();
	}

	private void injectShieldAndModeScripts(WebView view, @Nullable String url) {
		if (url == null || url.startsWith("about:") || url.startsWith("file://")
				|| url.startsWith("http://127.0.0.1")) {
			return;
		}
		if (shieldEngine.getMode() != PulseShieldEngine.ShieldMode.PURE_READER) {
			view.evaluateJavascript(PulseShieldEngine.buildCosmeticFilterScript(), null);
		}
		if (shieldEngine.getMode() == PulseShieldEngine.ShieldMode.MESH_SAVER) {
			view.evaluateJavascript(PulseShieldEngine.buildMeshSaverTapScript(), null);
		}
		try {
			String host = Uri.parse(url).getHost();
			if (host != null && PulseSocialVideoGuard.isSocialFeedHost(host)) {
				view.evaluateJavascript(PulseSocialVideoGuard.buildGuardScript(), null);
			}
		} catch (Exception ignored) {
		}
	}

	@SuppressLint("ClickableViewAccessibility")
	private void configureDraggableExitFullscreenButton() {
		final int touchSlop = ViewConfiguration.get(requireContext()).getScaledTouchSlop();
		final float[] downRaw = new float[2];
		final float[] startTrans = new float[2];
		final boolean[] dragging = new boolean[1];
		btnExitFullscreenFloating.setOnTouchListener((v, event) -> {
			switch (event.getActionMasked()) {
				case MotionEvent.ACTION_DOWN:
					downRaw[0] = event.getRawX();
					downRaw[1] = event.getRawY();
					startTrans[0] = v.getTranslationX();
					startTrans[1] = v.getTranslationY();
					dragging[0] = false;
					v.setAlpha(0.9f);
					return true;
				case MotionEvent.ACTION_MOVE:
					float dx = event.getRawX() - downRaw[0];
					float dy = event.getRawY() - downRaw[1];
					if (!dragging[0] && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) {
						dragging[0] = true;
					}
					if (dragging[0]) {
						v.setTranslationX(startTrans[0] + dx);
						v.setTranslationY(startTrans[1] + dy);
					}
					return true;
				case MotionEvent.ACTION_UP:
					v.setAlpha(0.58f);
					if (!dragging[0]) {
						v.performClick();
						exitFullscreen();
					}
					return true;
				case MotionEvent.ACTION_CANCEL:
					v.setAlpha(0.58f);
					return true;
				default:
					return false;
			}
		});
	}

	private void clampFloatingExitButton() {
		View parent = (View) btnExitFullscreenFloating.getParent();
		if (parent == null) return;
		float maxDx = Math.max(0f, parent.getWidth() - btnExitFullscreenFloating.getWidth());
		float maxDy = Math.max(0f, parent.getHeight() - btnExitFullscreenFloating.getHeight());
		btnExitFullscreenFloating.setTranslationX(
				Math.max(-maxDx, Math.min(0f, btnExitFullscreenFloating.getTranslationX())));
		btnExitFullscreenFloating.setTranslationY(
				Math.max(-maxDy, Math.min(0f, btnExitFullscreenFloating.getTranslationY())));
	}

	private void hideSystemBars() {
		if (!isAdded()) return;
		if (getActivity() instanceof AppCompatActivity) {
			ActionBar ab = ((AppCompatActivity) getActivity()).getSupportActionBar();
			if (ab != null) ab.hide();
		}
		Window window = requireActivity().getWindow();
		WindowInsetsControllerCompat controller =
				WindowCompat.getInsetsController(window, window.getDecorView());
		controller.setSystemBarsBehavior(
				WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
		controller.hide(WindowInsetsCompat.Type.systemBars());
	}

	private void enterFullscreen(boolean fromHtml5Video) {
		if (!isAdded()) return;
		if (!isFullscreen) {
			isFullscreen = true;
			adaptiveVideoWasVisible = btnAdaptiveVideo.getVisibility() == View.VISIBLE;
			cardMeshMonitor.setVisibility(View.GONE);
			barBrowserNav.setVisibility(View.GONE);
			rowBrowserModes.setVisibility(View.GONE);
			rowBrowserFavorites.setVisibility(View.GONE);
			btnAdaptiveVideo.setVisibility(View.GONE);
			hideSystemBars();
		}
		if (fromHtml5Video) {
			fullscreenVideoContainer.setVisibility(View.VISIBLE);
		}
		btnExitFullscreenFloating.setVisibility(View.VISIBLE);
		btnExitFullscreenFloating.bringToFront();
		updateNavButtons();
	}

	private void exitFullscreen() {
		if (!isAdded() && !isFullscreen && customVideoView == null) return;
		isFullscreen = false;

		if (customVideoView != null) {
			fullscreenVideoContainer.removeView(customVideoView);
			fullscreenVideoContainer.setVisibility(View.GONE);
			customVideoView = null;
			WebChromeClient.CustomViewCallback cb = customVideoCallback;
			customVideoCallback = null;
			if (cb != null) cb.onCustomViewHidden();
		}

		btnExitFullscreenFloating.setVisibility(View.GONE);
		btnExitFullscreenFloating.setTranslationX(0f);
		btnExitFullscreenFloating.setTranslationY(0f);

		cardMeshMonitor.setVisibility(View.VISIBLE);
		barBrowserNav.setVisibility(View.VISIBLE);
		rowBrowserModes.setVisibility(View.VISIBLE);
		rowBrowserFavorites.setVisibility(
				bookmarkManager.getBookmarkCount() > 0 ? View.VISIBLE : View.GONE);
		btnAdaptiveVideo.setVisibility(adaptiveVideoWasVisible ? View.VISIBLE : View.GONE);

		if (isAdded()) {
			if (getActivity() instanceof AppCompatActivity) {
				ActionBar ab = ((AppCompatActivity) getActivity()).getSupportActionBar();
				if (ab != null) ab.show();
			}
			Window window = requireActivity().getWindow();
			WindowInsetsControllerCompat controller =
					WindowCompat.getInsetsController(window, window.getDecorView());
			controller.show(WindowInsetsCompat.Type.systemBars());
			updateNavButtons();
		}
	}

	private void updateNavButtons() {
		if (!isAdded() || webView == null) return;
		boolean canBack = webView.canGoBack();
		boolean canFwd = webView.canGoForward();
		btnBack.setEnabled(canBack);
		btnBack.setAlpha(canBack ? 1.0f : 0.38f);
		btnForward.setEnabled(canFwd);
		btnForward.setAlpha(canFwd ? 1.0f : 0.38f);
		webViewBackCallback.setEnabled(isFullscreen || customVideoView != null || canBack);
	}

	private void navigateTo(String input) {
		String trimmed = input.trim();
		if (trimmed.isEmpty()) return;
		if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
			if (trimmed.contains(".") && !trimmed.contains(" ")) {
				trimmed = "https://" + trimmed;
			} else {
				trimmed = "https://duckduckgo.com/?q=" + Uri.encode(trimmed);
			}
		}
		webView.getSettings().setAllowFileAccess(false);
		String clean = shieldEngine.sanitizeUrl(trimmed);
		currentPageUrl = clean;
		etBrowserUrl.setText(clean);
		currentMainPageHost = PulseShieldEngine.extractHost(clean);
		updateBookmarkStar();
		updateVideoActionVisibility(clean);

		if (router.getInternetGateways().isEmpty()
				&& !communityServerManager.hasSystemInternetUplink()) {
			PulseBookmarkManager.BookmarkItem bm = bookmarkManager.getBookmark(clean);
			if (bm != null && bm.offlineArchivePath != null
					&& new File(bm.offlineArchivePath).exists()) {
				openOfflineArchive(bm);
				return;
			}
			dtnManager.enqueueDeferredRequest(clean);
			Toast.makeText(requireContext(), R.string.pulse_dtn_queued, Toast.LENGTH_LONG).show();
			return;
		}
		webView.loadUrl(clean);
	}

	private void updateVideoActionVisibility(@Nullable String url) {
		if (!isAdded()) return;
		boolean isYt = PulseYouTubeExtractor.extractVideoId(url) != null;
		adaptiveVideoWasVisible = isYt;
		if (!isFullscreen) {
			btnAdaptiveVideo.setVisibility(isYt ? View.VISIBLE : View.GONE);
		}
	}

	private void loadAdaptiveYouTubePlayer() {
		String url = etBrowserUrl.getText().toString().trim();
		bgExecutor.execute(() -> {
			String html = videoEngine.tryBuildAdaptiveYouTubeHtml(url);
			runOnUiThreadUnlessDestroyed(() -> {
				if (html != null && isAdded()) {
					String baseUrl = html.contains("http://127.0.0.1")
							? "http://127.0.0.1/"
							: "https://www.youtube-nocookie.com/";
					webView.loadDataWithBaseURL(baseUrl, html,
							"text/html", "utf-8", null);
				}
			});
		});
	}

	public static boolean isSafeHttpUrl(@Nullable String url) {
		if (url == null) return false;
		String trimmed = url.trim();
		String lower = trimmed.toLowerCase(java.util.Locale.US);
		return lower.startsWith("http://") || lower.startsWith("https://");
	}

	private static String escapeHtmlText(String s) {
		return s.replace("&", "&amp;")
				.replace("<", "&lt;")
				.replace(">", "&gt;")
				.replace("\"", "&quot;")
				.replace("'", "&#39;");
	}

	private void loadWelcomeHomePage() {
		if (webView == null) return;
		boolean hasRoute = communityServerManager.hasSystemInternetUplink()
				|| !router.getInternetGateways().isEmpty();
		String statusColor = hasRoute ? "#84CC16" : "#94A3B8";
		String statusLabel = hasRoute
				? getString(R.string.pulse_browser_home_connected)
				: getString(R.string.pulse_browser_home_offline);
		StringBuilder links = new StringBuilder();
		for (PulseBookmarkManager.BookmarkItem item : bookmarkManager.getBookmarks()) {
			if (!isSafeHttpUrl(item.url)) continue;
			String rawTitle = item.title != null && !item.title.isEmpty() ? item.title : item.url;
			String safeTitle = escapeHtmlText(rawTitle);
			String safeUrl = escapeHtmlText(item.url.trim());
			links.append("<a class='bm' href='").append(safeUrl).append("'>")
					.append(safeTitle).append("</a>");
		}
		if (links.length() == 0) {
			links.append("<span class='hint'>")
					.append(getString(R.string.pulse_browser_home_hint))
					.append("</span>");
		}
		String html = "<!DOCTYPE html><html><head><meta charset='utf-8'>"
				+ "<meta name='viewport' content='width=device-width,initial-scale=1'>"
				+ "<style>body{font-family:sans-serif;background:#0B1120;color:#E2E8F0;"
				+ "padding:28px 20px;margin:0;text-align:center;}"
				+ ".title{font-size:24px;font-weight:700;color:#FFFFFF;margin:12px 0 6px;}"
				+ ".pill{display:inline-block;padding:5px 12px;border-radius:999px;"
				+ "background:#1E293B;font-size:12px;font-weight:600;color:" + statusColor + ";}"
				+ ".quick{margin-top:24px;display:flex;flex-wrap:wrap;gap:8px;justify-content:center;}"
				+ ".bm{background:#1E293B;color:#E2E8F0;text-decoration:none;padding:9px 14px;"
				+ "border-radius:10px;border:1px solid #334155;font-size:13px;}"
				+ ".hint{color:#94A3B8;font-size:13px;}</style></head><body>"
				+ "<div class='title'>Pulse</div>"
				+ "<div class='pill'>" + statusLabel + "</div>"
				+ "<div class='quick'>" + links + "</div>"
				+ "</body></html>";
		webView.loadDataWithBaseURL("about:blank", html, "text/html", "utf-8", null);
	}

	@Override
	public void onBlockedCountChanged(int totalBlocked) {
		runOnUiThreadUnlessDestroyed(this::updateShieldBadge);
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
		if (chipAdGuardDns != null) {
			chipAdGuardDns.setChecked(adGuardDnsResolver.isEnabled());
		}
		meshCoordinator.setMeshUiActive(true);
		router.addStatusListener(this);
		shieldEngine.addListener(this);
		updateShieldBadge();
		refreshQuickFavoritesBar();
		updateWebViewNetworkAvailability();
	}

	private void updateWebViewNetworkAvailability() {
		if (webView == null) return;
		try {
			boolean available = communityServerManager.hasSystemInternetUplink()
					|| !router.getInternetGateways().isEmpty();
			webView.setNetworkAvailable(available);
		} catch (Throwable ignored) {
		}
	}

	@Override
	public void onStop() {
		super.onStop();
		boolean changingConfigs = isAdded() && requireActivity().isChangingConfigurations();
		if (!changingConfigs && (isFullscreen || customVideoView != null)) {
			exitFullscreen();
		}
		meshCoordinator.setMeshUiActive(false);
		router.removeStatusListener(this);
		shieldEngine.removeListener(this);
	}

	@Override
	public void onDestroyView() {
		if (isFullscreen || customVideoView != null) {
			exitFullscreen();
		}
		super.onDestroyView();
		webViewBackCallback.setEnabled(false);
		if (webView != null) {
			try {
				webView.stopLoading();
				if (webView.getParent() instanceof ViewGroup) {
					((ViewGroup) webView.getParent()).removeView(webView);
				}
				webView.destroy();
			} catch (Throwable ignored) {
			}
			webView = null;
		}
	}

	@Override
	public void onDestroy() {
		super.onDestroy();
		bgExecutor.shutdownNow();
	}

	@Override
	public void onMeshStatusChanged(PulseMultipathRouter.MeshStatusSnapshot snap) {
		runOnUiThreadUnlessDestroyed(() -> {
			if (!isAdded() || getContext() == null) return;
			updateWebViewNetworkAvailability();
			tvMeshNodes.setText(getString(R.string.pulse_monitor_nodes,
					snap.normalPhoneNodes, snap.communityGatewayNodes));
			if (snap.linkSummary == PulseMultipathRouter.ActiveLinkSummary.WIFI_DIRECT_TURBO) {
				tvMeshLinkType.setText(R.string.pulse_monitor_link_wifi);
			} else if (snap.linkSummary == PulseMultipathRouter.ActiveLinkSummary.BLUETOOTH_ONLY) {
				tvMeshLinkType.setText(R.string.pulse_monitor_link_bt);
			} else {
				tvMeshLinkType.setText(R.string.pulse_monitor_link_none);
			}
			if (switchShareInternet.isChecked() != snap.shareInternetEnabled) {
				switchShareInternet.setChecked(snap.shareInternetEnabled);
			}
			String urlText = etBrowserUrl != null && etBrowserUrl.getText() != null
					? etBrowserUrl.getText().toString().trim() : "";
			if ((currentPageUrl == null || currentPageUrl.startsWith("about:"))
					&& urlText.isEmpty()) {
				loadWelcomeHomePage();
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
			addIfMissing(needed, Manifest.permission.POST_NOTIFICATIONS);
		} else {
			addIfMissing(needed, Manifest.permission.ACCESS_FINE_LOCATION);
		}
		if (Build.VERSION.SDK_INT >= 37) {
			addIfMissing(needed, "android.permission.ACCESS_LOCAL_NETWORK");
		}
		if (!needed.isEmpty()) {
			requestPermissions(needed.toArray(new String[0]), REQ_MESH_PERMISSIONS);
		}
	}

	@Override
	public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
			@NonNull int[] grantResults) {
		super.onRequestPermissionsResult(requestCode, permissions, grantResults);
		if (requestCode == REQ_MESH_PERMISSIONS) {
			meshCoordinator.refreshTransports();
		}
	}

	private void addIfMissing(List<String> needed, String permission) {
		if (ContextCompat.checkSelfPermission(requireContext(), permission)
				!= PackageManager.PERMISSION_GRANTED) {
			needed.add(permission);
		}
	}
}
