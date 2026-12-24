package io.github.lincanyitse.telafati.codec.nativeapi;

import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import io.github.lincanyitse.telafati.codec.AudioCodecException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;

/**
 * 自研 native 动态库 {@code tela_audio} 的加载与 Direct Mapping 注册。
 *
 * <p>加载顺序（命中即止）：
 *
 * <ol>
 *   <li>JVM 参数 {@code -Dtela.audio.native.path=<文件或目录>}
 *   <li>JVM 参数 {@code -Dtela.audio.native.dev.dir=<构建目录>}
 *   <li>开发环境自寻：从当前工作目录向上查找 {@code native/build/[Release/]&lt;libFile&gt;}
 *   <li>JAR 内置资源 {@code /native/&lt;os-arch&gt;/&lt;libFile&gt;} 解压到系统临时目录后加载
 *   <li>系统 {@code java.library.path} 中的 {@code tela_audio}
 * </ol>
 */
public final class NativeAudio {

    private static volatile boolean loaded;
    private static volatile Throwable lastFailure;
    private static volatile String loadedPathDescription;

    private NativeAudio() {}

    /**
     * 当前平台标识。
     *
     * @return {@code os-arch} 形式，如 {@code "windows-x86_64"}、{@code "linux-aarch64"}
     */
    public static String platformId() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String osPart;
        if (os.contains("win")) osPart = "windows";
        else if (os.contains("mac") || os.contains("darwin")) osPart = "osx";
        else if (os.contains("linux")) osPart = "linux";
        else osPart = os;

        String archPart;
        if (arch.contains("aarch64") || arch.contains("arm64")) archPart = "aarch64";
        else if (arch.contains("amd64") || arch.contains("x86_64")) archPart = "x86_64";
        else archPart = arch;
        return osPart + "-" + archPart;
    }

    /**
     * 当前平台的动态库文件名。
     *
     * @return Windows 为 {@code "tela_audio.dll"}，macOS 为 {@code "libtela_audio.dylib"}， 其余平台为
     *     {@code "libtela_audio.so"}
     */
    public static String libraryFileName() {
        String p = platformId();
        if (p.startsWith("windows")) return "tela_audio.dll";
        if (p.startsWith("osx")) return "libtela_audio.dylib";
        return "libtela_audio.so";
    }

    /**
     * 按 5 步顺序解析、加载并注册 native 库（顺序见类注释），随后校验 ABI 版本； 全局仅执行一次，重复调用直接返回。
     *
     * @throws UnsatisfiedLinkError 加载失败或 ABI 版本不匹配时
     */
    public static synchronized void ensureLoaded() {
        if (loaded) return;
        try {
            NativeLibrary lib = resolveLibrary();
            Native.register(TelaAudioLibrary.class, lib);
            int abi = TelaAudioLibrary.ta_abi_version();
            if (abi != TelaAudioLibrary.ABI_VERSION) {
                throw new UnsatisfiedLinkError(
                        String.format(
                                "tela_audio ABI 不匹配: native=0x%x, java=0x%x；请重新构建 native 库（scripts/build-native）",
                                abi, TelaAudioLibrary.ABI_VERSION));
            }
            loaded = true;
        } catch (Throwable t) {
            lastFailure = t;
            throw new UnsatisfiedLinkError(
                    "无法加载自研音频 native 库 tela_audio（平台 "
                            + platformId()
                            + "）: "
                            + t.getMessage()
                            + "。请先运行 scripts/build-native.sh / .ps1 构建，或通过 -Dtela.audio.native.path 指定动态库路径。");
        }
    }

    /**
     * 探测 native 库是否可加载（内部调用 {@link #ensureLoaded()}，任何失败都返回 false）。
     *
     * @return 可加载且 ABI 匹配时返回 true
     */
    public static boolean isAvailable() {
        try {
            ensureLoaded();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 实际加载的动态库路径描述。
     *
     * @return 绝对路径，或 {@code "java.library.path:tela_audio"} 形式；会先确保已加载
     */
    public static String loadedPathDescription() {
        ensureLoaded();
        return loadedPathDescription;
    }

    /**
     * native 库版本字符串。
     *
     * @return 版本字符串；会先确保已加载
     */
    public static String libraryVersion() {
        ensureLoaded();
        return TelaAudioLibrary.ta_version();
    }

    /**
     * 最近一次加载失败的异常。
     *
     * @return 失败异常，成功加载后为 {@code null}
     */
    public static Throwable lastFailure() {
        return lastFailure;
    }

    private static NativeLibrary resolveLibrary() {
        String fileName = libraryFileName();

        String explicit = System.getProperty("tela.audio.native.path");
        if (explicit != null && !explicit.isBlank()) {
            Path p = Path.of(explicit.trim());
            if (Files.isDirectory(p)) p = p.resolve(fileName);
            if (Files.isRegularFile(p)) {
                loadedPathDescription = p.toAbsolutePath().toString();
                return NativeLibrary.getInstance(p.toAbsolutePath().toString());
            }
            throw new UnsatisfiedLinkError("tela.audio.native.path 指向的文件不存在: " + p);
        }

        String devDir = System.getProperty("tela.audio.native.dev.dir");
        if (devDir != null && !devDir.isBlank()) {
            Path dir = Path.of(devDir.trim());
            Path found =
                    firstExisting(dir.resolve(fileName), dir.resolve("Release").resolve(fileName));
            if (found != null) return loadByPath(found);
        }

        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath();
        for (int depth = 0; depth <= 5 && cwd != null; depth++, cwd = cwd.getParent()) {
            Path found =
                    firstExisting(
                            cwd.resolve("native").resolve("build").resolve(fileName),
                            cwd.resolve("native")
                                    .resolve("build")
                                    .resolve("Release")
                                    .resolve(fileName));
            if (found != null) return loadByPath(found);
        }

        String resource = "/native/" + platformId() + "/" + fileName;
        try (InputStream in = NativeAudio.class.getResourceAsStream(resource)) {
            if (in != null) {
                byte[] bytes = in.readAllBytes();
                String contentHash = sha256Hex16(bytes);
                Path cacheDir =
                        Path.of(
                                System.getProperty("java.io.tmpdir"),
                                "tela-audio-native",
                                TelaAudioLibrary.ABI_VERSION_HEX,
                                contentHash,
                                platformId());
                Files.createDirectories(cacheDir);
                Path target = cacheDir.resolve(fileName);
                if (!Files.isRegularFile(target)) {
                    Path tmp =
                            cacheDir.resolve(
                                    fileName + "." + ProcessHandle.current().pid() + ".tmp");
                    Files.write(tmp, bytes);
                    try {
                        Files.move(
                                tmp,
                                target,
                                StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException e) {
                        try {
                            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                        } catch (IOException e2) {
                            // Windows 下另一个 JVM 已锁定同名文件：直接使用已存在副本
                            Files.deleteIfExists(tmp);
                        }
                    }
                }
                return loadByPath(target);
            }
        } catch (IOException e) {
            throw new UnsatisfiedLinkError("解压内置 native 库失败: " + e.getMessage());
        }

        System.loadLibrary("tela_audio");
        loadedPathDescription = "java.library.path:" + "tela_audio";
        return NativeLibrary.getInstance("tela_audio");
    }

    private static Path firstExisting(Path... candidates) {
        for (Path p : candidates) {
            if (Files.isRegularFile(p)) return p;
        }
        return null;
    }

    private static NativeLibrary loadByPath(Path p) {
        loadedPathDescription = p.toAbsolutePath().toString();
        return NativeLibrary.getInstance(p.toAbsolutePath().toString());
    }

    private static String sha256Hex16(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    // ---------- 内部编解码器便捷检查方法 ----------

    /**
     * 创建指定类型与方向的编解码句柄（创建后未 open，需先 set 参数再 {@code openHandle}）。
     *
     * @param codecType {@code TA_CODEC_*} 常量
     * @param direction {@code TA_DIR_ENCODE} 或 {@code TA_DIR_DECODE}
     * @return 新句柄指针
     * @throws AudioCodecException 创建失败时
     */
    public static Pointer createCodecHandle(int codecType, int direction) {
        ensureLoaded();
        PointerByReference ref = new PointerByReference();
        check(TelaAudioLibrary.ta_create(codecType, direction, ref), null, "ta_create");
        return ref.getValue();
    }

    /**
     * 设置句柄整型参数（open 前配置，部分参数 open 后可运行时调整）。
     *
     * @throws AudioCodecException 参数 ID 非法或设置失败时
     */
    public static void setInt(Pointer handle, int param, int value) {
        check(
                TelaAudioLibrary.ta_set_int(handle, param, value),
                handle,
                "ta_set_int(" + param + ")");
    }

    /**
     * 读取句柄整型参数。
     *
     * @return 参数值
     * @throws AudioCodecException 参数 ID 非法或读取失败时
     */
    public static int getInt(Pointer handle, int param) {
        IntByReference ref = new IntByReference();
        check(TelaAudioLibrary.ta_get_int(handle, param, ref), handle, "ta_get_int(" + param + ")");
        return ref.getValue();
    }

    /**
     * 读取句柄的二进制参数（如 ID3v2 标签、SpeexHeader），内部完成“先探测长度再读取”的两步调用。
     *
     * @param handle 已打开的 native 句柄
     * @param param 参数 ID（{@link TelaAudioLibrary#TA_PARAM_HEADER_DATA}）
     * @return 实际读取到的字节数组（无数据时返回长度为 0 的数组）
     */
    public static byte[] getData(Pointer handle, int param) {
        IntByReference size = new IntByReference(0);
        check(
                TelaAudioLibrary.ta_get_data(handle, param, null, size),
                handle,
                "ta_get_data(" + param + " size)");
        int need = size.getValue();
        if (need <= 0) return new byte[0];
        byte[] buf = new byte[need];
        IntByReference actual = new IntByReference(need);
        check(
                TelaAudioLibrary.ta_get_data(handle, param, buf, actual),
                handle,
                "ta_get_data(" + param + ")");
        return actual.getValue() == buf.length ? buf : Arrays.copyOf(buf, actual.getValue());
    }

    /**
     * 打开句柄：应用全部已设参数并初始化底层编解码器。
     *
     * @throws AudioCodecException 初始化失败时
     */
    public static void openHandle(Pointer handle) {
        check(TelaAudioLibrary.ta_open(handle), handle, "ta_open");
    }

    /**
     * 检查 native 返回码：非 {@code TA_OK} 时抛出携带底层错误描述的 {@link AudioCodecException}。
     *
     * @param rc native 返回码
     * @param handle 句柄（无句柄调用传 {@code null}）
     * @param op 操作名（拼入错误消息）
     * @throws AudioCodecException rc 非 {@code TA_OK} 时
     */
    public static void check(int rc, Pointer handle, String op) {
        if (rc == TelaAudioLibrary.TA_OK) return;
        String detail = null;
        if (handle != null) {
            detail = TelaAudioLibrary.ta_last_error(handle);
        }
        if (detail == null || detail.isEmpty()) {
            detail = TelaAudioLibrary.ta_error_string(rc);
        }
        throw new AudioCodecException(rc, op + " 失败 (" + rc + "): " + detail);
    }
}
