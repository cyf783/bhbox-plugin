package bh.box.plugin.pyspider;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;
import com.chaquo.python.internal.Common;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Chaquopy 官方启动链路 Platform（适配免安装插件化场景，15.0.1 语义）。
 *
 * 与官方 AndroidPlatform 的启动流程一致：
 * - getPath(): 提取 .imy / cacert.pem 到 filesDir/chaquopy（SP 哈希增量），
 *   返回冒号拼接的 .imy 绝对路径供 native 启动。
 * - onStart(): 调用 java.android.initialize(importerContext, buildJson, app_path)，
 *   由 Chaquopy Python 侧完成 AssetFinder 注册、sys.path、site.addsitedir、SSL CA 懒加载。
 *
 * 插件化适配点：
 * - Chaquopy 资产位于插件 APK 内，宿主 AssetManager 不可见 → 把 files/chaquopy
 *   打包成只读快照 APK，经 PackageManager.getAssets() 打开，通过 ContextWrapper
 *   覆写 getAssets() 注入给 Python 的 importer。
 * - native 库位于插件 lib 目录而非宿主 nativeLibraryDir → 保留原 loadNativeLibs/
 *   findLibPath/detectABI/fixPythonapi/preloadNativeExtensions 链路。
 */
public class Platform extends Python.Platform {

    private static final String[] OBSOLETE_FILES = {"app.zip", "requirements.zip", "chaquopy.mp3", "stdlib.mp3", "chaquopy.zip", "lib-dynload", "stdlib.zip", "bootstrap.zip", "stdlib-common.zip", "ticket.txt"};
    private static final String[] OBSOLETE_CACHE = {"AssetFinder"};

    private final SharedPreferences preferences;
    private final JSONObject assetHashes;
    private final JSONObject buildJson;
    private final AssetManager assets;
    private final Context context;
    private final Context importerContext;
    private final String abi;

    Platform(Context context) {
        this.context = context.getApplicationContext();
        preferences = this.context.getSharedPreferences(Common.ASSET_DIR, Context.MODE_PRIVATE);
        try {
            buildJson = readBuild(new FileInputStream(new File(this.context.getFilesDir(), "chaquopy/build.json")));
            if (!buildJson.getString("python_version").equals("3.8")) throw new IOException("Unsupported Python version");
            assetHashes = buildJson.getJSONObject("assets");
            loadNativeLibs(buildJson.getString("python_version"));
            abi = detectABI();
            assets = getRuntimeAssets(this.context.getFilesDir());
            importerContext = createImporterContext();
        } catch (IOException | JSONException | UnsatisfiedLinkError e) {
            throw new RuntimeException("Failed to initialize Chaquopy", e);
        }
        // Python 侧 AssetFinder 通过 jclass 反射读取该静态字段，必须在启动前赋值
        AndroidPlatform.ABI = abi;
    }

    private Context createImporterContext() {
        return new ContextWrapper(context) {
            @Override
            public AssetManager getAssets() {
                return assets;
            }
        };
    }

    @Override
    @NonNull
    public String getPath() {
        String[] pathAssets = {Common.assetZip(Common.ASSET_STDLIB, Common.ABI_COMMON), Common.assetZip(Common.ASSET_BOOTSTRAP), Common.ASSET_BOOTSTRAP_NATIVE + "/" + abi};
        String[] extractionAssets = Arrays.copyOf(pathAssets, pathAssets.length + 1);
        extractionAssets[pathAssets.length] = Common.ASSET_CACERT;
        try {
            deleteObsolete(context.getFilesDir(), OBSOLETE_FILES);
            deleteObsolete(context.getCacheDir(), OBSOLETE_CACHE);
            extractAssets(extractionAssets);
        } catch (IOException e) {
            throw new RuntimeException("Failed to extract Chaquopy assets for " + abi, e);
        }
        return getPythonPath(pathAssets);
    }

    @Override
    public void onStart(@NonNull Python py) {
        String[] appPath = {Common.ASSET_APP, Common.ASSET_REQUIREMENTS, Common.ASSET_STDLIB + "-" + abi};
        py.getModule("java.android").callAttr("initialize", importerContext, buildJson, appPath);
        fixPythonapi(py);
        preloadNativeExtensions(py);
    }

    private JSONObject readBuild(InputStream input) throws IOException, JSONException {
        try {
            return new JSONObject(new String(readFully(input), StandardCharsets.UTF_8));
        } catch (JSONException e) {
            throw new IOException("Invalid build.json", e);
        }
    }

    // ==================== 快照机制：让 Python 经 AssetManager 读到插件资产 ====================

    private AssetManager getRuntimeAssets(File directory) throws IOException, JSONException {
        File snapshot = new File(directory, "assets-" + assetHashes.getString("app.imy") + ".apk");
        if (!snapshot.isFile()) writeSnapshot(snapshot, directory);
        pruneSnapshots(directory, snapshot);
        return openSnapshot(snapshot);
    }

    private void pruneSnapshots(File directory, File snapshot) throws IOException {
        File[] snapshots = directory.listFiles();
        if (snapshots != null) for (File file : snapshots) if (file.isFile() && file.getName().matches("assets-[0-9a-f]{40}\\.apk") && !file.equals(snapshot) && !file.delete() && file.exists()) throw new IOException("Unable to remove old Python asset snapshot");
    }

    private AssetManager openSnapshot(File snapshot) throws IOException {
        try {
            if ((Os.stat(snapshot.getPath()).st_mode & 0222) != 0) throw new IOException("Python asset snapshot is writable");
            ApplicationInfo info = new ApplicationInfo(context.getApplicationInfo());
            info.sourceDir = info.publicSourceDir = snapshot.getPath();
            info.splitSourceDirs = info.splitPublicSourceDirs = null;
            return context.getPackageManager().getResourcesForApplication(info).getAssets();
        } catch (ErrnoException | PackageManager.NameNotFoundException e) {
            throw new IOException("Unable to open Python asset snapshot", e);
        }
    }

    private void writeSnapshot(File snapshot, File directory) throws IOException {
        File temporary = File.createTempFile("assets-", ".tmp", directory);
        try (FileOutputStream output = new FileOutputStream(temporary); ZipOutputStream zip = new ZipOutputStream(output)) {
            Os.chmod(temporary.getPath(), 0400);
            File assetDir = new File(directory, Common.ASSET_DIR);
            java.util.Iterator<String> keys = assetHashes.keys();
            while (keys.hasNext()) {
                String path = keys.next();
                File file = new File(assetDir, path);
                if (!file.isFile()) throw new IOException("Missing packaged asset: " + file);
                try (InputStream input = new FileInputStream(file)) {
                    addEntry(zip, "assets/" + Common.ASSET_DIR + "/" + path, readFully(input));
                }
            }
            zip.finish();
            output.getFD().sync();
            Os.rename(temporary.getPath(), snapshot.getPath());
        } catch (ErrnoException e) {
            throw new IOException("Unable to prepare Python asset snapshot", e);
        } finally {
            if (!temporary.delete() && temporary.exists()) throw new IOException("Unable to remove Python asset staging file");
        }
    }

    private void addEntry(ZipOutputStream zip, String path, byte[] bytes) throws IOException {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        ZipEntry entry = new ZipEntry(path);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(bytes.length);
        entry.setCrc(crc.getValue());
        entry.setTime(0);
        zip.putNextEntry(entry);
        zip.write(bytes);
        zip.closeEntry();
    }

    // ==================== 官方 getPath 语义：SP 哈希增量提取 ====================

    private String getPythonPath(String[] pathAssets) {
        File assetDir = new File(context.getFilesDir(), Common.ASSET_DIR);
        StringBuilder path = new StringBuilder();
        for (String asset : pathAssets) {
            if (path.length() > 0) path.append(File.pathSeparatorChar);
            path.append(new File(assetDir, asset).getAbsolutePath());
        }
        return path.toString();
    }

    private void deleteObsolete(File baseDir, String[] filenames) {
        for (String filename : filenames) deleteRecursive(new File(baseDir, Common.ASSET_DIR + "/" + filename));
    }

    private void extractAssets(String[] roots) throws IOException {
        SharedPreferences.Editor editor = preferences.edit();
        for (String root : roots) extractAssetRoot(editor, root);
        editor.apply();
    }

    private void extractAssetRoot(SharedPreferences.Editor editor, String root) throws IOException {
        boolean directory = !assetHashes.has(root);
        if (!extractAssetTree(editor, root)) throw new IOException("Missing packaged asset: " + root);
        if (directory) cleanExtractedDir(root);
    }

    private boolean extractAssetTree(SharedPreferences.Editor editor, String path) throws IOException {
        if (assetHashes.has(path)) {
            extractAsset(editor, path);
            return true;
        }
        String[] children = assets.list(Common.ASSET_DIR + "/" + path);
        if (children == null || children.length == 0) return false;
        boolean extracted = false;
        for (String child : children) extracted |= extractAssetTree(editor, path + "/" + child);
        return extracted;
    }

    private void extractAsset(SharedPreferences.Editor editor, String path) throws IOException {
        String fullPath = Common.ASSET_DIR + "/" + path;
        File outFile = new File(context.getFilesDir(), fullPath);
        String preferenceKey = "asset." + path;
        String newHash = assetHashes.optString(path, "");
        if (!outFile.exists() || !preferences.getString(preferenceKey, "").equals(newHash)) {
            writeAtomically(outFile, assets.open(fullPath));
            editor.putString(preferenceKey, newHash);
        }
    }

    private void cleanExtractedDir(String directory) {
        File outDir = new File(context.getFilesDir(), Common.ASSET_DIR + "/" + directory);
        File[] files = outDir.listFiles();
        if (files == null) return;
        for (File file : files) {
            String path = directory + "/" + file.getName();
            if (file.isDirectory()) cleanExtractedDir(path);
            else if (!assetHashes.has(path)) file.delete();
        }
    }

    private void writeAtomically(File outFile, InputStream input) throws IOException {
        File temporary = File.createTempFile("asset-", ".tmp", outFile.getParentFile());
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = input.read(buffer)) != -1) output.write(buffer, 0, n);
        } finally {
            input.close();
        }
        if (!temporary.renameTo(outFile)) {
            temporary.delete();
            throw new IOException("Unable to write " + outFile);
        }
    }

    private void deleteRecursive(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursive(child);
        if (file.exists()) file.delete();
    }

    // ==================== 插件化 native 链路（保留自 LitePlatform） ====================

    /**
     * 加载 Chaquopy 所需的 native 库。
     * 顺序：crypto/ssl/sqlite 依赖 → libpython → chaquopy_java
     */
    private void loadNativeLibs(String pyVer) {
        String[] suffixes = {"chaquopy", "python"};
        String[] prefixes = {"crypto_", "ssl_", "sqlite3_"};
        for (String suffix : suffixes) {
            for (String prefix : prefixes) {
                try { System.loadLibrary(prefix + suffix); } catch (UnsatisfiedLinkError ignored) {}
            }
        }
        try {
            System.loadLibrary("python" + pyVer);
        } catch (UnsatisfiedLinkError e) {
            throw new RuntimeException("Failed to load python lib: " + e.getMessage(), e);
        }
        try { System.loadLibrary("chaquopy_java"); } catch (UnsatisfiedLinkError ignored) {}

        // 预加载 .so 到 classloader namespace，Python dlopen 依赖解析需要
        preloadToClassLoaderNs();
    }

    private void preloadToClassLoaderNs() {
        File chaquopyDir = new File(context.getFilesDir(), Common.ASSET_DIR);
        String[] dirs = {"requirements-common", "requirements-" + abi, "stdlib-" + abi, "app"};
        for (String dirName : dirs) {
            File dir = new File(chaquopyDir, dirName);
            if (dir.exists()) loadSoRecursive(dir);
        }
    }

    private void loadSoRecursive(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.isDirectory()) loadSoRecursive(file);
            else if (file.getName().endsWith(".so")) {
                try { System.load(file.getAbsolutePath()); } catch (UnsatisfiedLinkError ignored) {}
            }
        }
    }

    /**
     * 修复 ctypes.pythonapi 的 Python C API 符号可见性。
     * System.loadLibrary 以 RTLD_LOCAL 加载 libpython，ctypes.pythonapi 找不到符号；
     * 用 RTLD_GLOBAL 重开 libpython 并替换 ctypes.pythonapi。
     */
    private void fixPythonapi(Python py) {
        try {
            String libPath = findLibPath("libpython" + buildJson.getString("python_version") + ".so");
            if (libPath == null) return;
            PyObject ctypesMod = py.getModule("ctypes");
            int mode = 2 | 0x100; // RTLD_NOW | RTLD_GLOBAL
            ctypesMod.callAttr("CDLL", libPath, mode);
            PyObject pyDLL = ctypesMod.callAttr("PyDLL", libPath, mode);
            py.getModule("builtins").callAttr("setattr", ctypesMod, "pythonapi", pyDLL);
        } catch (Exception ignored) {}
    }

    /**
     * 用 ctypes.CDLL(RTLD_GLOBAL) 递归预加载解压目录中的全部 .so 文件。
     * System.load() 加载到 classloader namespace，Python 的 dlopen 看不到。
     */
    private void preloadNativeExtensions(Python py) {
        try {
            PyObject ctypesMod = py.getModule("ctypes");
            int mode = 2 | 0x100; // RTLD_NOW | RTLD_GLOBAL
            File chaquopyDir = new File(context.getFilesDir(), Common.ASSET_DIR);
            String[] dirs = {"requirements-common", "requirements-" + abi, "stdlib-" + abi, "app"};
            for (String dirName : dirs) {
                File dir = new File(chaquopyDir, dirName);
                if (dir.exists()) preloadSoRecursive(ctypesMod, mode, dir);
            }
        } catch (Exception ignored) {}
    }

    private void preloadSoRecursive(PyObject ctypesMod, int mode, File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.isDirectory()) {
                preloadSoRecursive(ctypesMod, mode, file);
            } else if (file.getName().endsWith(".so")) {
                try {
                    ctypesMod.callAttr("CDLL", file.getAbsolutePath(), mode);
                } catch (Exception ignored) {}
            }
        }
    }

    private String detectABI() {
        String[] abis = Build.SUPPORTED_ABIS;
        for (String candidate : abis) {
            File testFile = new File(context.getFilesDir(), "chaquopy/stdlib-" + candidate + ".imy");
            if (testFile.exists()) return candidate;
        }
        throw new RuntimeException("None of this device's ABIs " + Arrays.toString(abis) + " are supported.");
    }

    /**
     * 查找已加载 .so 库的完整路径。
     * 优先从插件包的 lib 目录查找，回退到 /proc/self/maps。
     */
    private String findLibPath(String libName) {
        try {
            File libDir = new File(context.getFilesDir(), "plugins/bh.box.plugin.pyspider/lib");
            if (libDir.exists() && libDir.isDirectory()) {
                File found = findSoRecursive(libDir, libName);
                if (found != null) return found.getAbsolutePath();
            }
        } catch (Exception ignored) {}
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/maps"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.contains(libName)) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length >= 6) {
                        String p = parts[parts.length - 1];
                        if (p.endsWith(".so")) return p;
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private File findSoRecursive(File dir, String libName) {
        File[] files = dir.listFiles();
        if (files == null) return null;
        for (File file : files) {
            if (file.isDirectory()) {
                File found = findSoRecursive(file, libName);
                if (found != null) return found;
            } else if (file.getName().equals(libName)) {
                return file;
            }
        }
        return null;
    }

    private byte[] readFully(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = input.read(buffer)) != -1) output.write(buffer, 0, n);
        input.close();
        return output.toByteArray();
    }
}
