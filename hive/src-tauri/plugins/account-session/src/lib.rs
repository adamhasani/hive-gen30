#[cfg(mobile)]
use serde::{Deserialize, Serialize};
#[cfg(mobile)]
use tauri::{
  ipc::Channel,
  plugin::{Builder, PluginHandle, TauriPlugin},
  AppHandle, Manager, Runtime,
};

#[cfg(target_os = "ios")]
tauri::ios_plugin_binding!(init_plugin_account_session);

#[cfg(mobile)]
pub struct MobileSessionBridge<R: Runtime>(pub PluginHandle<R>);

#[cfg(mobile)]
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct OpenMobileAccountPayload {
  pub provider_id: String,
  pub provider_name: String,
  pub uuid: String,
  pub alias: String,
  pub auto_alias: bool,
  /// gen8-B8: last known quota label for the native web header bar
  /// (e.g. "99% left"); optional — older callers omit it.
  #[serde(default, skip_serializing_if = "Option::is_none")]
  pub quota_text: Option<String>,
  /// gen8.1: remaining quota percent (0–100, REMAINING semantics — the
  /// same value the in-app list shows). The native header prefers this
  /// over quota_text so its framing matches the app ("97% left", never
  /// the site's used-framing label like "3% used").
  #[serde(default, skip_serializing_if = "Option::is_none")]
  pub quota_percent: Option<u8>,
  pub entry_url: String,
  pub allowed_hosts: Vec<String>,
  /// gen12: per-session link behaviour — when true, external links
  /// tapped inside this account's WebView open in a Chrome Custom Tab
  /// instead of the full browser app (follows the user's setting).
  #[serde(default)]
  pub open_links_custom_tab: bool,
  pub proxy_url: Option<String>,
  pub timezone: Option<String>,
  pub timezone_init_script: Option<String>,
  pub switch_seq: u64,
  pub view_instance_id: u64,
  pub is_cold_start: bool,
}

#[cfg(mobile)]
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MobileCapabilitiesResponse {
  pub multi_profile_supported: bool,
  pub profile_names: Vec<String>,
}

#[cfg(mobile)]
#[derive(Debug, Clone, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum MobileSessionEvent {
  #[serde(rename_all = "camelCase")]
  PageCommitVisible {
    provider_id: String,
    uuid: String,
    switch_seq: u64,
    view_instance_id: u64,
    url: String,
  },
  #[serde(rename_all = "camelCase")]
  IdentityDetected {
    provider_id: String,
    uuid: String,
    switch_seq: u64,
    view_instance_id: u64,
    identity: String,
    #[serde(default)]
    avatar_url: Option<String>,
    #[serde(default)]
    quota_text: Option<String>,
    #[serde(default)]
    quota_percent: Option<u8>,
    #[serde(default)]
    quota_detail_json: Option<String>,
    /// gen14: persona colour captured by the page probe (`#rrggbb`).
    #[serde(default)]
    persona_color: Option<String>,
  },
  #[serde(rename_all = "camelCase")]
  SessionFailed {
    switch_seq: u64,
    view_instance_id: u64,
    reason: String,
  },
  #[serde(rename_all = "camelCase")]
  ActivityClosed {
    switch_seq: u64,
    view_instance_id: u64,
  },
  #[serde(rename_all = "camelCase")]
  ExternalAuthUnavailable {
    switch_seq: u64,
    view_instance_id: u64,
    reason: String,
    #[serde(default)]
    url: Option<String>,
  },
  #[serde(rename_all = "camelCase")]
  OAuthCallback {
    url: String,
  },
  #[serde(rename_all = "camelCase")]
  RecreateRequested {
    previous_switch_seq: u64,
  },
  #[serde(rename_all = "camelCase")]
  UpdateProgress {
    stage: String,
    downloaded: u64,
    #[serde(default)]
    total: Option<u64>,
    #[serde(default)]
    percent: Option<u8>,
    message: String,
  },
  #[serde(rename_all = "camelCase")]
  SessionLoggedOut {
    provider_id: String,
    uuid: String,
    switch_seq: u64,
    view_instance_id: u64,
  },
  /// gen8-A1: a Web-mode download finished and was saved to the device
  /// Downloads folder; the frontend indexes it into Media Vault.
  #[serde(rename_all = "camelCase")]
  DownloadCompleted {
    provider_id: String,
    uuid: String,
    switch_seq: u64,
    view_instance_id: u64,
    filename: String,
    mime_type: String,
  },
  /// gen11: the in-page web watcher saw the account's page finish a
  /// reply (stop control gone + assistant text stable). `foreground`
  /// is true when the user is looking at that page right now.
  #[serde(rename_all = "camelCase")]
  WebWatchFinished {
    provider_id: String,
    uuid: String,
    switch_seq: u64,
    view_instance_id: u64,
    foreground: bool,
  },
  /// gen11: the in-page web watcher saw an approval/attention prompt
  /// on the account's page.
  /// gen20: `sig` fingerprints the prompt's container text so the
  /// frontend can tell a NEW prompt from a re-emission of the same
  /// page state (and honour dismissals).
  #[serde(rename_all = "camelCase")]
  WebWatchApproval {
    provider_id: String,
    uuid: String,
    switch_seq: u64,
    view_instance_id: u64,
    approval_kind: String,
    #[serde(default)]
    url: String,
    #[serde(default)]
    sig: String,
    foreground: bool,
    /// gen27: periodic liveness re-emission of a prompt that is still
    /// on screen (frontend live-registry refresh; no notification).
    #[serde(default)]
    reconfirm: bool,
  },
  /// gen20: the web watcher reports a previously flagged approval
  /// prompt is gone — dismissed/handled on the page, or the user
  /// opened the account and no prompt is present. The frontend drops
  /// the "Perlu kamu" room item for the account.
  #[serde(rename_all = "camelCase")]
  WebWatchApprovalCleared {
    provider_id: String,
    uuid: String,
    switch_seq: u64,
    view_instance_id: u64,
  },
  /// gen12: content shared into Hive from another app (ACTION_SEND or
  /// PROCESS_TEXT). Images are copied by the receiver activity first;
  /// `image_path` points at the durable copy in the app cache inbox.
  #[serde(rename_all = "camelCase")]
  ShareReceived {
    share_kind: String,
    #[serde(default)]
    text: String,
    #[serde(default)]
    subject: String,
    #[serde(default)]
    image_path: String,
    #[serde(default)]
    image_name: String,
    #[serde(default)]
    mime_type: String,
  },
  /// gen12: a home-screen shortcut (dynamic account shortcut, pinned
  /// account icon, or a static shortcuts.xml entry) was tapped.
  /// `target` is "account" | "needsyou" | "home".
  #[serde(rename_all = "camelCase")]
  ShortcutTarget {
    target: String,
    #[serde(default)]
    provider_id: String,
    #[serde(default)]
    uuid: String,
  },
}

#[cfg(mobile)]
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MobileFetchTextResponse {
  pub status: u16,
  pub body: String,
}

#[cfg(target_os = "android")]
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AndroidInstallApkResponse {
  pub status: String,
  pub message: String,
}

#[cfg(mobile)]
pub fn init<R: Runtime>() -> TauriPlugin<R> {
  Builder::new("account-session")
    .setup(|app, api| {
      #[cfg(target_os = "android")]
      let handle =
        api.register_android_plugin("com.ldjx.accountmanager", "AccountSessionPlugin")?;
      #[cfg(target_os = "ios")]
      let handle = api.register_ios_plugin(init_plugin_account_session)?;
      app.manage(MobileSessionBridge(handle));
      Ok(())
    })
    .build()
}

#[cfg(mobile)]
pub async fn subscribe_events(
  app: &AppHandle,
  channel: Channel<serde_json::Value>,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "subscribeEvents",
      serde_json::json!({ "channel": channel }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
pub async fn set_ui_language(
  app: &AppHandle,
  english: bool,
  // gen18: lets new native strings render real Indonesian (text3)
  // instead of the English fallback the zh/en-only layer used before.
  indonesian: bool,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "setUiLanguage",
      serde_json::json!({ "english": english, "indonesian": indonesian }),
    )
    .await
    .map(|_| ())
    .map_err(|err| err.to_string())
}

#[cfg(mobile)]
pub async fn check_capabilities(app: &AppHandle) -> Result<MobileCapabilitiesResponse, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async("checkCapabilities", serde_json::json!({}))
    .await
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
pub async fn open_account_session(
  app: &AppHandle,
  payload: OpenMobileAccountPayload,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>("openAccountSession", payload)
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
pub async fn update_account_title(
  app: &AppHandle,
  switch_seq: u64,
  title: &str,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "updateAccountTitle",
      serde_json::json!({ "switchSeq": switch_seq, "title": title }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
struct MobileRevealSessionResponse {
  revealed: bool,
}

/// Bring the already-open account web session activity to the front without
/// re-binding it (which would release and reload its page). Returns false
/// when no live activity shows that account — caller falls back to a full
/// open.
#[cfg(mobile)]
pub async fn reveal_account_session(
  app: &AppHandle,
  provider_id: &str,
  uuid: &str,
) -> Result<bool, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  let resp: MobileRevealSessionResponse = bridge
    .0
    .run_mobile_plugin_async(
      "revealAccountSession",
      serde_json::json!({ "providerId": provider_id, "uuid": uuid }),
    )
    .await
    .map_err(|e| e.to_string())?;
  Ok(resp.revealed)
}

#[cfg(mobile)]
pub async fn close_active_session(app: &AppHandle, switch_seq: u64) -> Result<(), String> {  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "closeActiveSession",
      serde_json::json!({ "switchSeq": switch_seq }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
pub async fn delete_profile(app: &AppHandle, uuid: &str) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "deleteProfile",
      serde_json::json!({ "uuid": uuid }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MobileImportedCookie {
  pub name: String,
  pub value: String,
  pub domain: String,
  pub path: String,
  pub secure: bool,
  pub http_only: bool,
  pub same_site: Option<String>,
  pub max_age_secs: Option<i64>,
}

#[cfg(mobile)]
pub async fn copy_profile_cookie(
  app: &AppHandle,
  uuid: &str,
  url: &str,
  text: Option<String>,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "copyProfileCookie",
      serde_json::json!({ "uuid": uuid, "url": url, "text": text }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
pub async fn import_profile_cookies(
  app: &AppHandle,
  uuid: &str,
  url: &str,
  cookies: Vec<String>,
  cookie_specs: Vec<MobileImportedCookie>,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "importProfileCookies",
      serde_json::json!({
        "uuid": uuid,
        "url": url,
        "cookies": cookies,
        "cookieSpecs": cookie_specs,
      }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MobileExportedCookie {
  pub name: String,
  pub value: String,
  pub domain: String,
  pub path: String,
  pub secure: bool,
  pub http_only: bool,
  pub same_site: Option<String>,
  pub max_age_secs: Option<i64>,
}

#[cfg(mobile)]
#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct MobileExportCookiesResponse {
  cookies: Vec<MobileExportedCookie>,
}

#[cfg(mobile)]
pub async fn export_profile_cookies(
  app: &AppHandle,
  uuid: &str,
  allowed_hosts: Vec<String>,
  urls: Vec<String>,
) -> Result<Vec<MobileExportedCookie>, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  let resp: MobileExportCookiesResponse = bridge
    .0
    .run_mobile_plugin_async(
      "exportProfileCookies",
      serde_json::json!({ "uuid": uuid, "allowedHosts": allowed_hosts, "urls": urls }),
    )
    .await
    .map_err(|e| e.to_string())?;
  Ok(resp.cookies)
}

#[cfg(mobile)]
pub async fn open_external_url(app: &AppHandle, url: &str) -> Result<(), String> {
  open_external_url_with_tab(app, url, false).await
}

/// gen12: like `open_external_url`, but when `custom_tab` is set the
/// link opens in a Chrome Custom Tab (default-browser engine with an
/// in-app feel) instead of switching to the full browser app.
#[cfg(mobile)]
pub async fn open_external_url_with_tab(
  app: &AppHandle,
  url: &str,
  custom_tab: bool,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "openExternalUrl",
      serde_json::json!({ "url": url, "customTab": custom_tab }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MobileVoiceInputResponse {
  pub text: String,
  pub cancelled: bool,
}

/// gen12: native voice input for the Direct composer — launches the
/// system speech recognizer UI (RecognizerIntent) and resolves with
/// the recognised text. No auto-send anywhere: the caller inserts the
/// text into the composer draft.
#[cfg(mobile)]
pub async fn start_voice_input(
  app: &AppHandle,
  language: &str,
) -> Result<MobileVoiceInputResponse, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async(
      "startVoiceInput",
      serde_json::json!({ "language": language }),
    )
    .await
    .map_err(|e| e.to_string())
}

/// gen12: deliver text into an account's Web-stage composer. If that
/// account's web activity is alive it inserts immediately; otherwise
/// the text stays queued natively and is inserted when the session's
/// page next finishes loading.
#[cfg(mobile)]
pub async fn queue_composer_text(
  app: &AppHandle,
  provider_id: &str,
  uuid: &str,
  text: &str,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "queueComposerText",
      serde_json::json!({ "providerId": provider_id, "uuid": uuid, "text": text }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MobileShortcutAccount {
  pub provider_id: String,
  pub uuid: String,
  pub label: String,
}

/// gen12: publish the long-press app-icon account shortcuts (dynamic).
#[cfg(mobile)]
pub async fn publish_shortcuts(
  app: &AppHandle,
  accounts: Vec<MobileShortcutAccount>,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "publishShortcuts",
      serde_json::json!({ "accounts": accounts }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MobilePinShortcutResponse {
  pub pinned: bool,
}

/// gen12: ask the launcher to pin one account as its own home-screen
/// icon. The system shows its own confirmation UI (user gesture).
#[cfg(mobile)]
pub async fn pin_account_shortcut(
  app: &AppHandle,
  provider_id: &str,
  uuid: &str,
  label: &str,
) -> Result<bool, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  let resp: MobilePinShortcutResponse = bridge
    .0
    .run_mobile_plugin_async(
      "pinAccountShortcut",
      serde_json::json!({ "providerId": provider_id, "uuid": uuid, "label": label }),
    )
    .await
    .map_err(|e| e.to_string())?;
  Ok(resp.pinned)
}

#[cfg(target_os = "android")]
pub async fn open_auth_tab(app: &AppHandle, url: &str) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "openAuthTab",
      serde_json::json!({ "url": url }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(target_os = "ios")]
#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct MobileWebAuthResponse {
  callback_url: String,
}

#[cfg(target_os = "ios")]
pub async fn authenticate_web_session(
  app: &AppHandle,
  url: &str,
  callback_scheme: &str,
  ephemeral: bool,
) -> Result<String, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  let resp: MobileWebAuthResponse = bridge
    .0
    .run_mobile_plugin_async(
      "authenticateWebSession",
      serde_json::json!({
        "url": url,
        "callbackScheme": callback_scheme,
        "ephemeral": ephemeral,
      }),
    )
    .await
    .map_err(|e| e.to_string())?;
  Ok(resp.callback_url)
}

#[cfg(mobile)]
pub async fn fetch_text(
  app: &AppHandle,
  url: &str,
  user_agent: &str,
  accept: Option<&str>,
) -> Result<MobileFetchTextResponse, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async(
      "fetchText",
      serde_json::json!({
        "url": url,
        "userAgent": user_agent,
        "accept": accept,
      }),
    )
    .await
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
pub async fn http_request(
  app: &AppHandle,
  method: &str,
  url: &str,
  headers: std::collections::HashMap<String, String>,
  body: Option<String>,
) -> Result<MobileFetchTextResponse, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async(
      "httpRequest",
      serde_json::json!({
        "method": method,
        "url": url,
        "headers": headers,
        "body": body,
      }),
    )
    .await
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MobileScanQrResponse {
  pub content: String,
  pub cancelled: bool,
}

#[cfg(mobile)]
pub async fn scan_qr_code(app: &AppHandle) -> Result<MobileScanQrResponse, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async("scanQrCode", serde_json::json!({}))
    .await
    .map_err(|e| e.to_string())
}

#[cfg(target_os = "android")]
pub async fn download_and_install_apk(
  app: &AppHandle,
  url: &str,
  sha256: Option<&str>,
  filename: &str,
  user_agent: &str,
) -> Result<AndroidInstallApkResponse, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async(
      "downloadAndInstallApk",
      serde_json::json!({
        "url": url,
        "sha256": sha256,
        "filename": filename,
        "userAgent": user_agent,
      }),
    )
    .await
    .map_err(|e| e.to_string())
}

/// Payload for one web-relay group turn executed by the Android plugin's
/// headless per-profile WebView host. The command resolves as soon as the
/// turn is accepted; all progress/final events flow through the channel as
/// JSON objects: `{kind:"progress", state, text, transient}` and a terminal
/// `{kind:"final", state, text, finalUrl?, error?}` (or
/// `{kind:"failed", error}` for host-level failures before the page ran).
#[cfg(target_os = "android")]
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RelayTurnPayload {
  pub job_id: String,
  pub provider_id: String,
  pub uuid: String,
  pub start_url: String,
  pub allowed_hosts: Vec<String>,
  pub proxy_url: Option<String>,
  pub timezone_init_script: Option<String>,
  pub net_hook_js: String,
  pub send_js: String,
  pub poll_js: String,
  pub timeout_ms: u64,
}

#[cfg(target_os = "android")]
pub async fn start_relay_turn(
  app: &AppHandle,
  payload: RelayTurnPayload,
  channel: Channel<serde_json::Value>,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  let mut value = serde_json::to_value(&payload).map_err(|e| e.to_string())?;
  value
    .as_object_mut()
    .ok_or_else(|| "relay payload serialization failed".to_string())?
    .insert(
      "channel".to_string(),
      serde_json::to_value(channel).map_err(|e| e.to_string())?,
    );
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>("startRelayTurn", value)
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(target_os = "android")]
pub async fn cancel_relay_turn(app: &AppHandle, job_id: &str) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "cancelRelayTurn",
      serde_json::json!({ "jobId": job_id }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}
