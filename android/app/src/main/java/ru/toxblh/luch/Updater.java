// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/**
 * Self-update from the releases on ALS (Forgejo) or GitHub, only in the "github" build (BuildConfig.SELF_UPDATE): F-Droid and Play update the
 * app themselves and do not allow an app to do it. docs/updates.md has the whole story.
 *
 * A release is taken only if it is final (not a draft or a pre-release), newer than this app, has the signed
 * {@link #ASSET} with a SHA-256 digest, the download matches that digest, and the APK is signed with the same key as
 * the running app. The system installer checks the key again.
 */
final class Updater {
    /** Release feeds in order, separated by "|": ALS (Forgejo) first, GitHub as the fallback (build.gradle). */
    static final String LATEST = BuildConfig.UPDATE_FEEDS;
    static final String DIGEST_SUFFIX = ".sha256";
    static final String ASSET = "luch-release.apk";
    /** The release APK itself, for a person who downloads it by hand when this copy cannot install it. */
    static final String RELEASE_APK = "https://github.com/Luch-stream/luch-android/releases/latest/download/" + ASSET;
    /** The same releases on ALS, named next to it. */
    static final String RELEASES_ALS = "https://altlinux.space/Luch/luch-android/releases";
    private static final int TIMEOUT_MS = 15_000;
    private static final long MAX_APK = 50L * 1024 * 1024;

    /** A release newer than this app. */
    static final class Release {
        final String version, url;
        /** Hex SHA-256 of the APK; null until fetched from {@link #digestUrl} (Forgejo has no digest field). */
        String sha256;
        final String digestUrl;

        Release(String version, String url, String sha256, String digestUrl) {
            this.version = version;
            this.url = url;
            this.sha256 = sha256;
            this.digestUrl = digestUrl;
        }
    }

    /** The newest release found by the last check, or null. Shown on the status screen. */
    static volatile Release available;
    /** Downloading or waiting for the installer. */
    static volatile boolean installing;
    private static final long FIRST_CHECK_MS = 60_000, CHECK_EVERY_MS = 24 * 60 * 60 * 1000L, RECHECK_MS = 30 * 60_000L;
    private static volatile long lastCheckMs;
    private static final String REOPEN = "update_reopen";

    private Updater() {
    }

    static boolean enabled() {
        return BuildConfig.SELF_UPDATE;
    }

    static String currentVersion(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "0";
        }
    }

    /** Compares dotted version numbers ("v0.10" > "0.9", "1.0" == "1.0.0"); anything after a number is ignored. */
    static int compare(String a, String b) {
        int[] x = numbers(a), y = numbers(b);
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? x[i] : 0, q = i < y.length ? y[i] : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    private static int[] numbers(String v) {
        String[] parts = v.trim().replaceFirst("^[vV]", "").split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String digits = parts[i].replaceFirst("\\D.*$", "");
            out[i] = digits.isEmpty() ? 0 : Integer.parseInt(digits);
        }
        return out;
    }

    /** The release's signed APK, or null if it has none (with a digest) or is not final. Does not compare versions. */
    static Release parse(JSONObject release) {
        if (release.optBoolean("draft") || release.optBoolean("prerelease")) return null;
        String version = release.optString("tag_name").replaceFirst("^[vV]", "");
        JSONArray assets = release.optJSONArray("assets");
        String url = "", digest = "", digestUrl = "";
        for (int i = 0; assets != null && i < assets.length(); i++) {
            JSONObject a = assets.optJSONObject(i);
            if (a == null) continue;
            String name = a.optString("name");
            if (ASSET.equals(name)) {
                url = a.optString("browser_download_url");
                digest = a.optString("digest");   // GitHub adds one to every asset
            } else if ((ASSET + DIGEST_SUFFIX).equals(name)) {
                digestUrl = a.optString("browser_download_url");   // Forgejo: the CI publishes it next to the APK
            }
        }
        if (url.isEmpty() || version.isEmpty()) return null;
        if (digest.matches("sha256:[0-9a-f]{64}")) return new Release(version, url, digest.substring(7), "");
        return digestUrl.isEmpty() ? null : new Release(version, url, null, digestUrl);
    }

    /**
     * Asks the feeds ({@code feeds}, separated by "|") one after another for a release newer than this app; the first
     * one that answers decides, a feed that fails passes the question on. Null if there is nothing newer.
     */
    static Release check(Context context, String feeds) throws IOException {
        IOException last = new IOException("no release feed");
        for (String feed : feeds.split("\\|")) {
            try {
                Release r = parse(new JSONObject(new String(get(feed, 1024 * 1024), StandardCharsets.UTF_8)));
                if (r == null || compare(r.version, currentVersion(context)) <= 0) return null;
                if (r.sha256 == null) {
                    String hex = new String(get(r.digestUrl, 1024), StandardCharsets.UTF_8).trim().split("\\s+")[0];
                    if (!hex.matches("[0-9a-f]{64}")) throw new IOException("bad digest file");
                    r.sha256 = hex;
                }
                return r;
            } catch (JSONException e) {
                last = new IOException("not a release: " + e.getMessage());
            } catch (IOException e) {
                last = e;
            }
        }
        throw last;
    }

    /** Downloads the APK to the cache and checks its digest; throws if it does not match. */
    static File download(Context context, Release r) throws IOException {
        File f = new File(context.getCacheDir(), "update.apk");
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        HttpURLConnection c = open(r.url);
        long total = 0;
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(f)) {
            byte[] b = new byte[64 * 1024];
            for (int n; (n = in.read(b)) > 0; ) {
                total += n;
                if (total > MAX_APK) throw new IOException("APK larger than " + MAX_APK);
                sha.update(b, 0, n);
                out.write(b, 0, n);
            }
        } finally {
            c.disconnect();
        }
        if (!hex(sha.digest()).equals(r.sha256)) {
            f.delete();
            throw new IOException("downloaded APK does not match the release's digest");
        }
        return f;
    }

    /** Whether the APK is signed with the same key as this app (an update from anyone else would be refused anyway). */
    /** Signed with the Android SDK's debug key (its certificate is always "CN=Android Debug"). */
    static boolean debugSigned(Context context) {
        PackageManager pm = context.getPackageManager();
        try {
            Signature[] mine;
            if (Build.VERSION.SDK_INT >= 28) {
                PackageInfo self = pm.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
                mine = self.signingInfo == null ? null : self.signingInfo.getApkContentsSigners();
            } else {
                mine = pm.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNATURES).signatures;
            }
            if (mine == null) return false;
            java.security.cert.CertificateFactory cf = java.security.cert.CertificateFactory.getInstance("X.509");
            for (Signature s : mine) {
                java.security.cert.X509Certificate c = (java.security.cert.X509Certificate)
                        cf.generateCertificate(new java.io.ByteArrayInputStream(s.toByteArray()));
                String dn = c.getSubjectX500Principal().getName().toLowerCase(java.util.Locale.ROOT);
                if (dn.contains("cn=android debug")) return true;
            }
            return false;
        } catch (PackageManager.NameNotFoundException | java.security.cert.CertificateException e) {
            return false;
        }
    }

    /** A package's name and signing certificates as one PackageManager call read them; certs null when it read none. */
    static final class Signed {
        final String pkg;
        final byte[][] certs;

        Signed(String pkg, byte[][] certs) {
            this.pkg = pkg;
            this.certs = certs;
        }
    }

    /** One PackageManager call, made only when its answer is needed; null when it found nothing. */
    interface Read {
        Signed read();
    }

    /**
     * Whether the archive is signed like this app: compared as the newer call (Android 9+, {@code mineNew} and
     * {@code theirsNew}; null before it) reads them and, when that reads no certificates on either side, as the older
     * one does. Android 9 reads no signing info from an archive (signingInfo null), which once counted as "another
     * key" and stopped the update for good.
     */
    static boolean sameSigner(String myPkg, Read mineNew, Read theirsNew, Read mineOld, Read theirsOld) {
        if (mineNew != null) {
            Signed m = mineNew.read(), t = theirsNew.read();
            if (readable(m) && readable(t)) return same(myPkg, m, t);
            if (t != null && t.pkg != null && !myPkg.equals(t.pkg)) return false;
        }
        Signed m = mineOld.read(), t = theirsOld.read();
        return readable(m) && readable(t) && same(myPkg, m, t);
    }

    private static boolean readable(Signed s) {
        return s != null && s.certs != null && s.certs.length > 0;
    }

    private static boolean same(String myPkg, Signed mine, Signed theirs) {
        return myPkg.equals(theirs.pkg) && Arrays.deepEquals(mine.certs, theirs.certs);
    }

    /**
     * Whether Samsung's Auto Blocker may be what stops the install: it came with One UI 6 (Android 14) and refuses
     * apps from anywhere but the stores, whatever the per-app switch says.
     */
    static boolean autoBlockerLikely(String manufacturer, int sdk) {
        return sdk >= 34 && samsung(manufacturer);
    }

    /** How long after the press an update sent to Android's "install unknown apps" page still goes on by itself. */
    static final long ASK_VALID_MS = 10 * 60_000L;
    private static final String ASKED_AT = "update_asked_at";

    static boolean askedRecently(long askedAtMs, long nowMs) {
        return askedAtMs > 0 && nowMs >= askedAtMs && nowMs - askedAtMs < ASK_VALID_MS;
    }

    /**
     * The person pressed the update and was sent to allow installs. Kept in the preferences: Android 11 ends the app
     * when that permission is given, and the screen comes back as a new process (LUCH-3D).
     */
    static void markAsked(Context context, boolean asked) {
        context.getSharedPreferences("luch", Context.MODE_PRIVATE).edit()
                .putLong(ASKED_AT, asked ? System.currentTimeMillis() : 0).apply();
    }

    /** Whether an update was asked for a moment ago and waits for the permission. */
    static boolean asked(Context context) {
        return askedRecently(context.getSharedPreferences("luch", Context.MODE_PRIVATE).getLong(ASKED_AT, 0),
                System.currentTimeMillis());
    }

    /** True once if an update asked for may go on now: the permission given and the release known again. */
    private static boolean takeAsked(Context context) {
        if (!asked(context) || Build.VERSION.SDK_INT < 26 || !context.getPackageManager().canRequestPackageInstalls()) {
            return false;
        }
        markAsked(context, false);
        return true;
    }

    /**
     * Why the update did not go on and what to do, shown under its button on the status screen with the download
     * link (LUCH-3D): set by the screen and by {@link UpdateReceiver}, cleared when an update starts.
     */
    static volatile String note;

    /** Samsung's Auto Blocker (One UI 6+) refuses apps from anywhere but the stores, whatever the per-app switch says. */
    static boolean samsung(String manufacturer) {
        return manufacturer != null && manufacturer.trim().equalsIgnoreCase("samsung");
    }

    static boolean sameSigner(Context context, File apk) {
        PackageManager pm = context.getPackageManager();
        String me = context.getPackageName(), path = apk.getPath();
        Read mineNew = null, theirsNew = null;
        if (Build.VERSION.SDK_INT >= 28) {
            mineNew = () -> signingInfo(installed(pm, me, PackageManager.GET_SIGNING_CERTIFICATES));
            theirsNew = () -> signingInfo(pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES));
        }
        @SuppressWarnings("deprecation") int legacy = PackageManager.GET_SIGNATURES;
        boolean same = sameSigner(me, mineNew, theirsNew,
                () -> signatures(installed(pm, me, legacy)),
                () -> signatures(pm.getPackageArchiveInfo(path, legacy)));
        Log.i(LuchService.TAG, "update: the APK is signed " + (same ? "like this app" : "with another key"));
        return same;
    }

    private static PackageInfo installed(PackageManager pm, String pkg, int flags) {
        try {
            return pm.getPackageInfo(pkg, flags);
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    private static Signed signingInfo(PackageInfo p) {
        if (p == null || Build.VERSION.SDK_INT < 28) return null;   // read only on Android 9+
        return new Signed(p.packageName, p.signingInfo == null ? null : bytes(p.signingInfo.getApkContentsSigners()));
    }

    @SuppressWarnings("deprecation")
    private static Signed signatures(PackageInfo p) {
        return p == null ? null : new Signed(p.packageName, bytes(p.signatures));
    }

    private static byte[][] bytes(Signature[] s) {
        if (s == null) return null;
        byte[][] out = new byte[s.length][];
        for (int i = 0; i < s.length; i++) out[i] = s[i].toByteArray();
        return out;
    }

    /**
     * Hands the APK to the system installer. Once Luch installed itself (Android 12+), later updates go through
     * without a question. If the system wants to ask anyway, {@link UpdateReceiver} brings up its dialog only when the
     * person asked for the update ({@code byUser}); a background update is dropped instead of popping up over a film.
     */
    static void install(Context context, File apk, boolean byUser) throws IOException {
        PackageInstaller pi = context.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(context.getPackageName());
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        int id = pi.createSession(params);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (InputStream in = new FileInputStream(apk); OutputStream out = s.openWrite("luch.apk", 0, apk.length())) {
                byte[] b = new byte[64 * 1024];
                for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
                s.fsync(out);
            }
            Intent done = new Intent(context, UpdateReceiver.class).putExtra(UpdateReceiver.BY_USER, byUser);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            s.commit(PendingIntent.getBroadcast(context, id, done, flags).getIntentSender());
        }
        Log.i(LuchService.TAG, "update handed to the installer: " + apk.length() + " bytes");
    }

    /**
     * Checks a minute after the service starts and then once a day. Installs by itself only when the system will not
     * ask anything (it would pop up over whatever is on the TV) and nothing is playing; otherwise the status screen
     * offers the update.
     */
    static void schedule(Context context, android.os.Handler main) {
        if (!enabled()) return;
        Context app = context.getApplicationContext();
        Runnable[] tick = new Runnable[1];
        tick[0] = () -> {
            checkInBackground(app, true);
            main.postDelayed(tick[0], CHECK_EVERY_MS);
        };
        main.postDelayed(tick[0], FIRST_CHECK_MS);
    }

    /**
     * When the status screen opens: a TV left on for days would otherwise learn of a release only at its daily
     * check. At most every half hour.
     */
    static void checkSoon(Context context) {
        if (!enabled() || installing) return;
        if (System.currentTimeMillis() - lastCheckMs < RECHECK_MS) return;
        checkInBackground(context.getApplicationContext(), false);
    }

    /**
     * Whether this copy can update itself at all: the github build, and not a release signed with the debug key
     * (Android installs no release over it). The status screen shows the update rows only then.
     */
    static final String OTHER_KEY = "update_other_key", OTHER_KEY_MESSAGE = "the release APK is signed with another key";

    /** Whether release {@code r} was found signed with a key other than this copy's: it cannot install over it. */
    static boolean otherKey(Context context, Release r) {
        return r != null && r.version.equals(context.getSharedPreferences("luch", Context.MODE_PRIVATE)
                .getString(OTHER_KEY, "")) && !misread(realFeed(context), mine(context));
    }

    /**
     * Whether this release's download was already refused by the key check, misread or not: not fetched again by
     * itself every day (the status screen's button still tries, and then says what to do).
     */
    static boolean failedOnKey(Context context, Release r) {
        return r != null && r.version.equals(context.getSharedPreferences("luch", Context.MODE_PRIVATE)
                .getString(OTHER_KEY, ""));
    }

    /**
     * Whether a release remembered as "signed with another key" was a misread: this copy has the release key and
     * the feed is the real one, so the release has it too. Up to 0.6.2 Android 9 read no certificates from the
     * download and took every release for another key's (LUCH-29, HiDPT Hi3751V350); once such a TV has a fixed
     * version, the remembered verdict must not keep it from the next update.
     */
    static boolean misread(boolean realFeed, byte[][] mine) {
        return realFeed && releaseKey(mine);
    }

    static boolean offered(Context context) {
        if (context.getPackageName().endsWith(".dev")) return false;   // -PluchDev: a separate app, never the release
        return enabled() && (BuildConfig.DEBUG || !debugSigned(context));
    }

    /**
     * A build signed with the debug key under the real app's id, updating from the real feed: the releases are signed
     * with the release key and can never install over it (LUCH-1L: a TV that took the old luch-debug.apk). The status
     * screen then says how to move to the release. Not with a feed of one's own (files/update-url, the emulator tests
     * of docs/updates.md), whose releases are signed with the same debug key.
     */
    static boolean stuckOnDebugKey(Context context) {
        return enabled() && !context.getPackageName().endsWith(".dev") && LATEST.equals(latestUrl(context))
                && debugSigned(context);
    }

    /**
     * SHA-256 of the certificate every release since 0.3 is signed with (CN=Luch, O=Toxblh), on GitHub and on ALS
     * alike: the key has never changed. A public value, as any APK's certificate is.
     */
    static final String RELEASE_CERT_SHA256 = "fd29e3a6b24ec724aa9c831711d423e9cb5c16ce80b90ed54e94890e6ca25d81";

    /** Whether one of these certificates is the release key's. */
    static boolean releaseKey(byte[][] certs) {
        if (certs == null) return false;
        try {
            for (byte[] c : certs) {
                if (c != null && hex(MessageDigest.getInstance("SHA-256").digest(c)).equals(RELEASE_CERT_SHA256)) return true;
            }
        } catch (NoSuchAlgorithmException e) {
            return false;
        }
        return false;
    }

    /**
     * Whether a copy signed with {@code mine} can never take a release from the real feed: its signer was read and is
     * not the release key (LUCH-29, LUCH-42: luch-debug.apk published under the real id up to 0.5.1, a fork's or
     * one's own build). Not with a feed of one's own ({@code ownFeed}: the emulator tests of docs/updates.md sign
     * their releases like the copy), and not when nothing was read: the downloaded APK's check decides then.
     */
    static boolean foreignKey(boolean ownFeed, byte[][] mine) {
        return !ownFeed && mine != null && mine.length > 0 && !releaseKey(mine);
    }

    /**
     * {@link #foreignKey(boolean, byte[][])} for this copy: the status screen says how to move to the release (the
     * link to it) rather than offering an update that would fail after the download, and nothing is fetched.
     */
    static boolean foreignKey(Context context) {
        if (!enabled() || context.getPackageName().endsWith(".dev")) return false;
        return foreignKey(!realFeed(context), mine(context));
    }

    /**
     * Luch's own release feeds: not a feed of one's own (files/update-url in a debug build) nor a fork's
     * (-PluchUpdateFeeds), whose releases carry another key than {@link #RELEASE_CERT_SHA256}.
     */
    private static boolean realFeed(Context context) {
        return realFeed(BuildConfig.UPDATE_FEEDS_DEFAULT, LATEST.equals(latestUrl(context)));
    }

    static boolean realFeed(boolean defaultFeeds, boolean noOverride) {
        return defaultFeeds && noOverride;
    }

    /** This copy's certificates: they cannot change while the process runs, so read once. */
    private static volatile byte[][] mineCached;

    /** This copy's signing certificates, as the newer call reads them, else the older one; null if neither does. */
    private static byte[][] mine(Context context) {
        byte[][] cached = mineCached;
        if (cached != null) return cached;
        PackageManager pm = context.getPackageManager();
        String me = context.getPackageName();
        Signed s = Build.VERSION.SDK_INT >= 28 ? signingInfo(installed(pm, me, PackageManager.GET_SIGNING_CERTIFICATES)) : null;
        if (!readable(s)) {
            @SuppressWarnings("deprecation") int legacy = PackageManager.GET_SIGNATURES;
            s = signatures(installed(pm, me, legacy));
        }
        if (readable(s)) mineCached = s.certs;
        return s == null ? null : s.certs;
    }

    /** "Check for updates" on the settings page: asks the feed at once (call off the main thread). */
    static Release checkNow(Context context) throws IOException {
        Context app = context.getApplicationContext();
        lastCheckMs = System.currentTimeMillis();
        Release r = check(app, latestUrl(app));
        available = r;
        Luch.notifyListeners();
        return r;
    }

    private static void checkInBackground(Context app, boolean mayInstall) {
        lastCheckMs = System.currentTimeMillis();
        if (!BuildConfig.DEBUG && debugSigned(app)) {
            // A release built locally (-PluchDebugSign): Android installs no release over it, so offering one would
            // only fail on the press. It is replaced by hand once (docs/updates.md).
            Log.i(LuchService.TAG, "update check: skipped, this copy is signed with the debug key");
            return;
        }
        new Thread(() -> {
            try {
                Release r = check(app, latestUrl(app));
                available = r;
                Luch.notifyListeners();
                if (r != null) Log.i(LuchService.TAG, "update available: " + r.version);
                if (r != null && foreignKey(app)) {
                    // Signed with another key than the releases': nothing it can install. The status screen says how
                    // to move to the release (LUCH-29, LUCH-42).
                    Log.i(LuchService.TAG, "update " + r.version + ": not offered, this copy is not signed with the release key");
                    return;
                }
                if (r != null && takeAsked(app)) {
                    // Back from allowing installs in a new process (Android 11 ends the app then): go on as asked.
                    Log.i(LuchService.TAG, "update " + r.version + ": allowed to install apps, going on as asked");
                    start(app, r, true);
                    return;
                }
                if (mayInstall && r != null && !failedOnKey(app, r) && !stuckOnDebugKey(app) && quiet(app) && idle(app)) {
                    start(app, r, false);
                }
            } catch (IOException e) {
                Log.i(LuchService.TAG, "update check: " + e.getMessage());
            }
        }, "luch-update-check").start();
    }

    /** Set before an update the person asked for: the status screen comes back once the new version starts. */
    static void markReopen(Context context, boolean reopen) {
        context.getSharedPreferences("luch", Context.MODE_PRIVATE).edit().putBoolean(REOPEN, reopen).apply();
    }

    /** True once, after an update the person started from the status screen. */
    static boolean takeReopen(Context context) {
        android.content.SharedPreferences prefs = context.getSharedPreferences("luch", Context.MODE_PRIVATE);
        if (!prefs.getBoolean(REOPEN, false)) return false;
        prefs.edit().remove(REOPEN).apply();
        return true;
    }

    /**
     * Debug builds only: a release feed of one's own in files/update-url, to try an update on an emulator
     * (docs/updates.md). Release builds always ask GitHub.
     */
    private static String latestUrl(Context context) {
        if (BuildConfig.DEBUG) {
            try {
                String url = new String(Compat.readFile(new File(context.getFilesDir(), "update-url")),
                        StandardCharsets.UTF_8).trim();
                if (!url.isEmpty()) return url;
            } catch (IOException ignored) {
                // no override
            }
        }
        return LATEST;
    }

    /** Android 12+ lets an app that installed itself update itself without asking. */
    static boolean quiet(Context context) {
        if (Build.VERSION.SDK_INT < 31) return false;
        PackageManager pm = context.getPackageManager();
        try {
            String installer = pm.getInstallSourceInfo(context.getPackageName()).getInstallingPackageName();
            return context.getPackageName().equals(installer) && pm.canRequestPackageInstalls();
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private static boolean idle(Context context) {
        android.media.AudioManager audio = Compat.service(context, android.media.AudioManager.class);
        return MirrorSession.current == null && !Bench.running() && (audio == null || !audio.isMusicActive());
    }

    /** Downloads, checks and installs {@code r} on a thread of its own; also from the status screen's button. */
    static void start(Context context, Release r, boolean byUser) {
        Context app = context.getApplicationContext();
        synchronized (Updater.class) {
            if (installing) {
                Log.i(LuchService.TAG, "update " + r.version + ": already under way");
                return;
            }
            installing = true;
        }
        note = null;
        Luch.notifyListeners();
        markReopen(app, byUser);
        new Thread(() -> {
            try {
                update(app, r, byUser);
            } catch (IOException e) {
                Log.w(LuchService.TAG, "update " + r.version + " failed: " + e.getMessage());
                if (e.getMessage() != null && e.getMessage().contains(OTHER_KEY_MESSAGE)) {
                    // This copy was signed elsewhere (a fork's build, a build of one's own): Android installs nothing
                    // over it, whatever is tried. Not a fault to report; remembered, so the release is not fetched
                    // again, and the status screen says how to move to it (LUCH-1L).
                    app.getSharedPreferences("luch", Context.MODE_PRIVATE).edit().putString(OTHER_KEY, r.version).apply();
                    if (misread(realFeed(app), mine(app))) {
                        // This copy has the release key, so the release has it too: its certificates were not read.
                        // Installing it by hand over this copy works, without uninstalling.
                        note = app.getString(R.string.update_unverified, r.version, RELEASE_APK);
                    }
                } else if (String.valueOf(e.getMessage()).contains("digest")) {
                    // A download that is not the release published: worth knowing about; a network hiccup is not.
                    Reports.error(app, "update " + r.version + ": " + e.getMessage(), null, null);
                }
                markReopen(app, false);
                installing = false;
                Luch.notifyListeners();
            }
        }, "luch-update").start();
    }

    /** Check, download, verify and install, in one go (call off the main thread). */
    static void update(Context context, Release r, boolean byUser) throws IOException {
        Log.i(LuchService.TAG, "update " + r.version + ": downloading" + (byUser ? ", asked for on the status screen" : ""));
        File apk = download(context, r);
        Log.i(LuchService.TAG, "update " + r.version + ": downloaded " + apk.length() + " bytes, digest matches");
        if (!sameSigner(context, apk)) {
            apk.delete();
            throw new IOException(OTHER_KEY_MESSAGE);
        }
        install(context, apk, byUser);
    }

    private static byte[] get(String url, int max) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[16 * 1024];
            for (int n; (n = in.read(b)) > 0; ) {
                if (out.size() + n > max) throw new IOException("answer too large");
                out.write(b, 0, n);
            }
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    private static HttpURLConnection open(String url) throws IOException {
        // The app allows plain HTTP (media from senders on the local network): updates insist on HTTPS themselves,
        // except for a debug build's own test feed.
        if (!BuildConfig.DEBUG && !url.startsWith("https://")) throw new IOException("not https: " + url);
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        c.setInstanceFollowRedirects(true);   // GitHub's asset links redirect to its storage (https to https)
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "Luch");
        int code = c.getResponseCode();
        if (code != 200) {
            c.disconnect();
            throw new IOException("HTTP " + code + " for " + url);
        }
        return c;
    }

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x));
        return s.toString();
    }
}
