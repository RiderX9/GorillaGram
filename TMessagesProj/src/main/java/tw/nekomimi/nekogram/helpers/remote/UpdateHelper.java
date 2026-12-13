package tw.nekomimi.nekogram.helpers.remote;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.text.TextUtils;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import xyz.nextalone.nagram.NaConfig;

public class UpdateHelper {

    public static final int UPDATE_OFF = 0;
    public static final int UPDATE_CHANNEL_RELEASE = 1;
    public static final int UPDATE_CHANNEL_BETA = 2;

    public static final String GITHUB_OWNER = "RiderX9";
    public static final String GITHUB_REPO = "GorillaGram";
    private static final String RELEASES_API_URL = "https://api.github.com/repos/" + GITHUB_OWNER + "/" + GITHUB_REPO + "/releases?per_page=15";
    public static final String RELEASES_PAGE_URL = "https://github.com/" + GITHUB_OWNER + "/" + GITHUB_REPO + "/releases";

    private static final Pattern VERSION_PATTERN = Pattern.compile("(?i)(?:^|[^0-9])v?(\\d+\\.\\d+(?:\\.\\d+){0,2})");
    private static final Pattern BUILD_CODE_PATTERN = Pattern.compile("\\((\\d{3,6})\\)");

    private final Map<String, ReleaseAssetMeta> assetMetaByUrl = new ConcurrentHashMap<>();

    public interface Delegate {
        void onTLResponse(TLRPC.TL_help_appUpdate res, String error);
    }

    public interface DownloadCallback {
        void onProgress(int percent);
        void onCompleted(File apkFile);
        void onError(String message);
    }

    public static class ReleaseAssetMeta {
        public final long size;
        public final String fileName;
        public final String htmlUrl;
        public final boolean isDirectApk;

        public ReleaseAssetMeta(long size, String fileName, String htmlUrl, boolean isDirectApk) {
            this.size = size;
            this.fileName = fileName;
            this.htmlUrl = htmlUrl;
            this.isDirectApk = isDirectApk;
        }
    }

    public static UpdateHelper getInstance() {
        return InstanceHolder.instance;
    }

    public static void cleanAppUpdate() {
        if (SharedConfig.pendingAppUpdate != null && SharedConfig.pendingAppUpdate.document != null) {
            File path = FileLoader.getInstance(UserConfig.selectedAccount).getPathToAttach(SharedConfig.pendingAppUpdate.document, true);
            if (path != null && path.exists()) {
                Utilities.globalQueue.postRunnable(() -> {
                    try {
                        if (!path.delete()) path.deleteOnExit();
                    } catch (Exception ignored) {
                    }
                });
            }
        }
        Utilities.globalQueue.postRunnable(() -> {
            try {
                File updatesDir = new File(ApplicationLoader.applicationContext.getCacheDir(), "updates");
                if (updatesDir.exists() && updatesDir.isDirectory()) {
                    File[] files = updatesDir.listFiles();
                    if (files != null) {
                        for (File f : files) {
                            if (f != null && !f.delete()) {
                                f.deleteOnExit();
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        });
        SharedConfig.pendingAppUpdate = null;
        SharedConfig.saveConfig();
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable);
    }

    public long getUpdateSize(String url) {
        if (TextUtils.isEmpty(url)) {
            return 0L;
        }
        ReleaseAssetMeta meta = assetMetaByUrl.get(url);
        return meta != null ? meta.size : 0L;
    }

    public String getFallbackReleaseUrl(String url) {
        if (!TextUtils.isEmpty(url)) {
            ReleaseAssetMeta meta = assetMetaByUrl.get(url);
            if (meta != null && !TextUtils.isEmpty(meta.htmlUrl)) {
                return meta.htmlUrl;
            }
        }
        return RELEASES_PAGE_URL;
    }

    public String getUpdateFileName(String url, String version) {
        if (!TextUtils.isEmpty(url)) {
            ReleaseAssetMeta meta = assetMetaByUrl.get(url);
            if (meta != null && !TextUtils.isEmpty(meta.fileName)) {
                return meta.fileName;
            }
        }
        String safeVersion = TextUtils.isEmpty(version) ? "latest" : version.replaceAll("[^a-zA-Z0-9._-]", "_");
        return "GorillaGram-" + safeVersion + ".apk";
    }

    public boolean isDirectApkUrl(String url) {
        if (TextUtils.isEmpty(url)) {
            return false;
        }
        ReleaseAssetMeta meta = assetMetaByUrl.get(url);
        if (meta != null) {
            return meta.isDirectApk;
        }
        return url.toLowerCase(Locale.US).endsWith(".apk");
    }

    public void checkNewVersionAvailable(Delegate delegate) {
        checkNewVersionAvailable(delegate, false, false);
    }

    public void checkNewVersionAvailable(Delegate delegate, boolean updateAlways) {
        checkNewVersionAvailable(delegate, updateAlways, updateAlways);
    }

    public void checkNewVersionAvailable(Delegate delegate, boolean updateAlways, boolean force) {
        if (delegate == null) {
            return;
        }
        final int channel = NaConfig.INSTANCE.getAutoUpdateChannel().Int();
        if (!force && !updateAlways && channel == UPDATE_OFF) {
            delegate.onTLResponse(null, null);
            return;
        }
        final boolean includePrereleases = channel == UPDATE_CHANNEL_BETA;

        Utilities.globalQueue.postRunnable(() -> {
            HttpURLConnection conn = null;
            try {
                conn = openConnectionWithRedirects(RELEASES_API_URL, true);
                int status = conn.getResponseCode();
                if (status < 200 || status >= 300) {
                    delegate.onTLResponse(null, "HTTP " + status);
                    return;
                }
                String body = readAllToString(conn.getInputStream());
                JSONArray releases = new JSONArray(body);

                JSONObject selectedRelease = null;
                for (int i = 0; i < releases.length(); i++) {
                    JSONObject release = releases.optJSONObject(i);
                    if (release == null || release.optBoolean("draft", false)) {
                        continue;
                    }
                    if (!includePrereleases && release.optBoolean("prerelease", false)) {
                        continue;
                    }
                    selectedRelease = release;
                    break;
                }

                if (selectedRelease == null) {
                    delegate.onTLResponse(null, null);
                    return;
                }

                String tagName = selectedRelease.optString("tag_name", "").trim();
                String releaseName = selectedRelease.optString("name", "").trim();
                String changelog = selectedRelease.optString("body", "").trim();
                String htmlUrl = selectedRelease.optString("html_url", RELEASES_PAGE_URL).trim();
                if (TextUtils.isEmpty(htmlUrl)) {
                    htmlUrl = RELEASES_PAGE_URL;
                }

                JSONObject bestAsset = selectBestApkAsset(selectedRelease.optJSONArray("assets"));
                String assetName = bestAsset != null ? bestAsset.optString("name", "").trim() : "";
                String assetUrl = bestAsset != null ? bestAsset.optString("browser_download_url", "").trim() : "";
                long assetSize = bestAsset != null ? bestAsset.optLong("size", 0L) : 0L;

                String remoteVersionStr = extractVersionString(releaseName, tagName, assetName);
                int remoteBuildCode = extractBuildCode(releaseName, tagName, assetName);
                boolean isNewer = updateAlways || isRemoteVersionNewer(remoteVersionStr, remoteBuildCode);

                if (!isNewer) {
                    delegate.onTLResponse(null, null);
                    return;
                }

                TLRPC.TL_help_appUpdate update = new TLRPC.TL_help_appUpdate();
                update.version = !TextUtils.isEmpty(remoteVersionStr)
                        ? remoteVersionStr
                        : (!TextUtils.isEmpty(tagName) ? tagName : releaseName);
                update.can_not_skip = false;
                boolean hasDirectApk = !TextUtils.isEmpty(assetUrl);
                update.url = hasDirectApk ? assetUrl : htmlUrl;
                update.flags |= 4;
                update.text = !TextUtils.isEmpty(changelog)
                        ? changelog
                        : "A new version of GorillaGram is available.";
                update.entities = new ArrayList<>();
                update.document = null;

                assetMetaByUrl.put(update.url, new ReleaseAssetMeta(assetSize, assetName, htmlUrl, hasDirectApk));
                delegate.onTLResponse(update, null);
            } catch (Exception e) {
                FileLog.e(e);
                delegate.onTLResponse(null, e.getMessage() != null ? e.getMessage() : "Network error");
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        });
    }

    public AtomicBoolean downloadAndInstallApk(Context context, String downloadUrl, String fileName, DownloadCallback callback) {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Utilities.globalQueue.postRunnable(() -> {
            HttpURLConnection conn = null;
            File tmpFile = null;
            try {
                File updatesDir = new File(context.getCacheDir(), "updates");
                if (!updatesDir.exists() && !updatesDir.mkdirs()) {
                    throw new IllegalStateException("Unable to create updates cache directory");
                }
                String safeName = TextUtils.isEmpty(fileName) ? "GorillaGram-update.apk" : fileName.replaceAll("[^a-zA-Z0-9._-]", "_");
                if (!safeName.toLowerCase(Locale.US).endsWith(".apk")) {
                    safeName += ".apk";
                }
                File finalFile = new File(updatesDir, safeName);
                tmpFile = new File(updatesDir, safeName + ".tmp");
                if (tmpFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpFile.delete();
                }

                conn = openConnectionWithRedirects(downloadUrl, false);
                int status = conn.getResponseCode();
                if (status < 200 || status >= 300) {
                    throw new IllegalStateException("HTTP " + status);
                }

                long totalSize = conn.getContentLengthLong();
                if (totalSize <= 0) {
                    totalSize = getUpdateSize(downloadUrl);
                }

                try (InputStream in = new BufferedInputStream(conn.getInputStream());
                     FileOutputStream out = new FileOutputStream(tmpFile)) {
                    byte[] buffer = new byte[16384];
                    long downloaded = 0;
                    int lastPercent = -1;
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        if (cancelled.get()) {
                            //noinspection ResultOfMethodCallIgnored
                            tmpFile.delete();
                            return;
                        }
                        out.write(buffer, 0, read);
                        downloaded += read;
                        if (totalSize > 0) {
                            int percent = (int) Math.min(100, (downloaded * 100L) / totalSize);
                            if (percent != lastPercent) {
                                lastPercent = percent;
                                final int p = percent;
                                AndroidUtilities.runOnUIThread(() -> {
                                    if (!cancelled.get() && callback != null) {
                                        callback.onProgress(p);
                                    }
                                });
                            }
                        }
                    }
                    out.flush();
                }

                if (cancelled.get()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpFile.delete();
                    return;
                }

                if (finalFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    finalFile.delete();
                }
                if (!tmpFile.renameTo(finalFile)) {
                    throw new IllegalStateException("Failed to finalize downloaded APK");
                }

                final File completedFile = finalFile;
                AndroidUtilities.runOnUIThread(() -> {
                    if (!cancelled.get() && callback != null) {
                        callback.onCompleted(completedFile);
                    }
                });
            } catch (Exception e) {
                FileLog.e(e);
                if (tmpFile != null && tmpFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpFile.delete();
                }
                if (!cancelled.get()) {
                    final String msg = e.getMessage() != null ? e.getMessage() : "Download failed";
                    AndroidUtilities.runOnUIThread(() -> {
                        if (callback != null) {
                            callback.onError(msg);
                        }
                    });
                }
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        });
        return cancelled;
    }

    public static boolean openApkFileInstall(Context context, File apkFile) {
        if (context == null || apkFile == null || !apkFile.exists()) {
            return false;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (!(context instanceof Activity)) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            Uri uri;
            if (Build.VERSION.SDK_INT >= 24) {
                uri = FileProvider.getUriForFile(context, ApplicationLoader.getApplicationId() + ".provider", apkFile);
            } else {
                uri = Uri.fromFile(apkFile);
            }
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            if (context instanceof Activity) {
                ((Activity) context).startActivityForResult(intent, 500);
            } else {
                context.startActivity(intent);
            }
            return true;
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }

    private static HttpURLConnection openConnectionWithRedirects(String urlString, boolean githubApi) throws Exception {
        String currentUrl = urlString;
        for (int hops = 0; hops < 6; hops++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(currentUrl).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(githubApi ? 15000 : 30000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "GorillaGram/" + BuildConfig.VERSION_NAME);
            if (githubApi) {
                conn.setRequestProperty("Accept", "application/vnd.github+json");
            }
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (TextUtils.isEmpty(location)) {
                    throw new IllegalStateException("Redirect missing Location header");
                }
                currentUrl = new URL(new URL(currentUrl), location).toString();
                githubApi = false;
                continue;
            }
            return conn;
        }
        throw new IllegalStateException("Too many redirects");
    }

    private static String readAllToString(InputStream in) throws Exception {
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int len;
            while ((len = stream.read(buf)) != -1) {
                out.write(buf, 0, len);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static JSONObject selectBestApkAsset(JSONArray assets) {
        if (assets == null || assets.length() == 0) {
            return null;
        }
        List<JSONObject> apkAssets = new ArrayList<>();
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) {
                continue;
            }
            String name = asset.optString("name", "").toLowerCase(Locale.US);
            String downloadUrl = asset.optString("browser_download_url", "");
            if (name.endsWith(".apk") && !TextUtils.isEmpty(downloadUrl)) {
                apkAssets.add(asset);
            }
        }
        if (apkAssets.isEmpty()) {
            return null;
        }
        for (String abi : Build.SUPPORTED_ABIS) {
            String abiLower = abi.toLowerCase(Locale.US);
            for (JSONObject asset : apkAssets) {
                if (asset.optString("name", "").toLowerCase(Locale.US).contains(abiLower)) {
                    return asset;
                }
            }
        }
        for (JSONObject asset : apkAssets) {
            if (asset.optString("name", "").toLowerCase(Locale.US).contains("universal")) {
                return asset;
            }
        }
        return apkAssets.get(0);
    }

    private static String extractVersionString(String... candidates) {
        for (String s : candidates) {
            if (TextUtils.isEmpty(s)) {
                continue;
            }
            Matcher m = VERSION_PATTERN.matcher(s);
            if (m.find()) {
                return m.group(1);
            }
        }
        return null;
    }

    private static int extractBuildCode(String... candidates) {
        for (String s : candidates) {
            if (TextUtils.isEmpty(s)) {
                continue;
            }
            Matcher m = BUILD_CODE_PATTERN.matcher(s);
            if (m.find()) {
                try {
                    return Integer.parseInt(m.group(1));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return 0;
    }

    private static boolean isRemoteVersionNewer(String remoteVersionStr, int remoteBuildCode) {
        String localVersionStr = BuildConfig.VERSION_NAME.split("-")[0];
        if (!TextUtils.isEmpty(remoteVersionStr)) {
            int cmp = compareVersionStrings(remoteVersionStr, localVersionStr);
            if (cmp > 0) {
                return true;
            }
            if (cmp < 0) {
                return false;
            }
        }
        return remoteBuildCode > BuildConfig.VERSION_CODE;
    }

    private static int compareVersionStrings(String a, String b) {
        String[] partsA = a.split("\\.");
        String[] partsB = b.split("\\.");
        int len = Math.max(partsA.length, partsB.length);
        for (int i = 0; i < len; i++) {
            int numA = i < partsA.length ? parseIntSafe(partsA[i]) : 0;
            int numB = i < partsB.length ? parseIntSafe(partsB[i]) : 0;
            if (numA != numB) {
                return Integer.compare(numA, numB);
            }
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9]", ""));
        } catch (Exception e) {
            return 0;
        }
    }

    private static final class InstanceHolder {
        private static final UpdateHelper instance = new UpdateHelper();
    }
}
