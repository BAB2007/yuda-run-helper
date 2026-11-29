package com.ledao.tester;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Updater —— 「发现新版本」那一步的界面与安装。
 *
 * <p>分工：{@link Cloud} 只负责"有没有新版"（网络 + 比 versionCode），
 * 这里负责"问用户 / 下载 / 校验 / 把安装器叫起来"。两件事分开写，
 * 是因为前者能离线回归（CloudTest），后者只能真机验。
 *
 * <h3>为什么下载要自己写（不用 DownloadManager）</h3>
 * <p>DownloadManager 下完只会丢一条通知，安装那一下仍然要 {@code content://}
 * 和一次授权；而"下到哪、校验失败怎么办、用户在哪个页面"全在系统手里，出错时
 * 我们只能说"你自己点通知栏"。APK 只有 2 MB（真机网络实测几秒），自己拉一遍
 * 反而能把进度条、sha256 校验、失败重试都放在一个地方，用户看得到。
 *
 * <h3>已知边界（文档和界面里都不许说成"一定成功"）</h3>
 * <ul>
 *   <li>Android 8+ 第一次装非市场应用，系统会拦一次：必须由用户去
 *       「允许安装未知应用」里点开。我们只能把那个页面跳出来，不能替他点。</li>
 *   <li>签名必须和已装的那份一致（本工程用固定的 {@code work/keys/ledao.keystore}）。
 *       换了签名就只能卸载重装 —— 这一步没有绕过的办法。</li>
 *   <li>厂商 ROM 可能对"下载目录里的 APK"做二次扫描，慢一点是正常的。</li>
 * </ul>
 */
public final class Updater {

    private Updater() { }

    private static final String MIME = "application/vnd.android.package-archive";

    /** 防止重复弹（启动检查 + 用户手动点，可能同时到）。 */
    private static boolean showing = false;

    // ==================================================================
    //  一、问用户
    // ==================================================================

    /**
     * @param st {@link Cloud#state} 的结果：1=可选 · 2=强制
     */
    public static void prompt(final Activity act, final Cloud.M m, final int st) {
        if (act == null || act.isFinishing() || showing) return;
        if (act.getPackageManager() == null) return;
        showing = true;

        final int my = Cloud.myVer(act);
        StringBuilder sb = new StringBuilder();
        sb.append("当前 v").append(verName(act)).append("  →  新版本 v").append(m.name)
                .append("（").append(mb(m.size)).append("）\n\n");
        if (m.note != null && m.note.trim().length() > 0) {
            sb.append("这一版：").append(m.note.trim()).append("\n\n");
        }
        sb.append("装完还是同一个包名、同一把签名 —— 直接覆盖安装，")
                .append("身份、设置、日志都还在，不用重新提取。");
        if (st == 2) {
            sb.append("\n\n⚠ 这一版低于最低支持版本，不更新会跑不了。");
        }

        AlertDialog.Builder b = new AlertDialog.Builder(act)
                .setTitle(st == 2 ? "必须更新到 v" + m.name : "发现新版本 v" + m.name)
                .setMessage(sb.toString())
                .setCancelable(st != 2)
                .setPositiveButton("立即更新", (d, w) -> {
                    showing = false;
                    download(act, m);
                });
        if (st == 2) {
            b.setNegativeButton("退出助手", (d, w) -> {
                showing = false;
                act.finish();
            });
        } else {
            b.setNegativeButton("以后再说", (d, w) -> {
                showing = false;
                // 记下"这一版我看过了"，下次启动不再烦他；出了更新的版本会再问
                Cloud.sp(act).edit().putInt(Cloud.K_SKIP, m.ver).apply();
            });
        }
        if (m.page != null && m.page.startsWith("http")) {
            b.setNeutralButton("去仓库看看", (d, w) -> {
                showing = false;
                openUrl(act, m.page);
            });
        }
        b.setOnDismissListener(d -> showing = false);
        try {
            b.show();
        } catch (Throwable t) {
            showing = false;
            Log.d("ledao", "更新弹窗失败：" + t);
        }
    }

    /**
     * ★ v1.0.50：手动检查**查不到清单**时的那一个弹窗。
     *
     * <p>以前这里是一句 Toast（"要么没网，要么两个源都不通"），飘一下就没了 ——
     * 用户 2026-10-25 报"1.0.48 没弹更新"时，我们连他到底是"没网"还是"没有新版"
     * 都分不清。现在改成：把**每个源通没通**写进正文，再给一个"打开仓库"的出口 ——
     * 浏览器能开、App 开不了的情况是存在的，那条路不能堵死。
     *
     * @param detail 形如 {@code gitee.com✗ cdn.jsdelivr.net✗ raw.githubusercontent.com✗}
     */
    public static void manualFail(final Activity act, final String detail) {
        if (act == null || act.isFinishing() || showing) return;
        showing = true;
        String d = (detail == null || detail.trim().length() == 0) ? "（没有更多细节）" : detail.trim();
        AlertDialog.Builder b = new AlertDialog.Builder(act)
                .setTitle("查不到更新清单")
                .setMessage("拉清单的结果：\n" + d
                        + "\n\n要么手机这会儿没网，要么这几个域名被网络/安全管家拦了。"
                        + "清单本身很小（不到 1 KB），网络一恢复就会自动再查一次。"
                        + "\n\n着急的话点「打开仓库」自己下 —— 安装包和更新清单在同一个仓库里。")
                .setCancelable(true)
                .setNegativeButton("知道了", (d2, w) -> showing = false)
                .setOnDismissListener(d2 -> showing = false);
        try {
            b.setNeutralButton("打开仓库", (d2, w) -> {
                showing = false;
                openUrl(act, Cloud.PAGE);
            });
        } catch (Throwable ignore) { }
        try {
            b.show();
        } catch (Throwable t) {
            showing = false;
            Log.d("ledao", "更新失败弹窗失败：" + t);
        }
    }

    // ==================================================================
    //  二、下载
    // ==================================================================

    /** 单个源的连接超时（毫秒）。死域名要尽快放弃，不能把整个下载拖死。 */
    private static final int CONNECT_MS = 6000;
    /** 单个源的读超时（毫秒）。2 MB 在 3G 上也就十几秒。 */
    private static final int READ_MS = 12000;
    /** 整个下载的兜底时限（毫秒）：超了就停，别让用户盯着一个死进度条。 */
    private static final long BUDGET_MS = 45000L;

    /**
     * ★★★ v1.0.66（用户 2026-11-29「点击立即更新以后界面卡死，无法更新」）。
     *
     * <h3>现场是什么</h3>
     * <p>清单里第一个下载源是 {@code raw.githubusercontent.com} —— 那个域名在国内
     * 基本是黑洞：DNS 能给一个地址，TCP 一握手就卡到超时（本机实测 6 秒连不上）。
     * 旧代码把它排在第一位，进度条于是停在「正在连接…」；而旧代码又是
     * {@code setCancelable(false)}、没有取消键 —— 用户连关都关不掉，
     * 只能杀进程。他描述的就是"卡死、无法更新"。
     *
     * <h3>这一版怎么改的</h3>
     * <ol>
     *   <li><b>能取消</b>：有「取消」键，按返回键也走，后台线程随时看 {@code abort}。</li>
     *   <li><b>说清在等谁</b>：正文写「正在连接 主机（第 i/n 个源）」，
     *       下的时候写「主机 · 43%（1.0 / 2.1 MB）」，看得出来是在干活还是卡住。</li>
     *   <li><b>单源封顶</b>：连接 6 秒 / 读 12 秒 / 整体 45 秒；超了换下一个源，
     *       绝不跟一个死域名耗着。</li>
     *   <li><b>每个源都验</b>：长度对上 + {@code sha256} 对上才算下好；坏包当场删掉换下一个源。</li>
     *   <li><b>失败有出口</b>：弹窗给「用浏览器下载」和「重试」—— 浏览器能跟 302、
     *       也能绕开 App 里某些 ROM 的拦截，这条路必须留着。</li>
     *   <li><b>主线程不干活</b>：建目录、查旧包、算 sha256 全在 worker 线程，
     *       界面只收结果（旧代码在主线程算过一次 sha256，2 MB 会抖一下）。</li>
     * </ol>
     */
    static void download(final Activity act, final Cloud.M m) {
        final File dir = ApkProvider.dir(act);
        final String fname = "ledao-v" + safe(m.name) + ".apk";
        final File out = new File(dir, fname);
        final boolean hasSha = m.sha != null && m.sha.length() > 0;
        final String firstUrl = (m.urls != null && !m.urls.isEmpty()) ? m.urls.get(0) : "";

        final ProgressDialog pd = new ProgressDialog(act);
        pd.setTitle("正在下载 v" + m.name);
        pd.setMessage("正在准备…");
        pd.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        pd.setMax(100);
        pd.setCancelable(true);
        pd.setCanceledOnTouchOutside(false);
        final boolean[] abort = {false};
        pd.setButton(DialogInterface.BUTTON_NEGATIVE, "取消", (d, w) -> {
            abort[0] = true;
            try { pd.dismiss(); } catch (Throwable ignore) { }
        });
        try {
            pd.show();
        } catch (Throwable t) {
            // 弹不出来也得接着下 —— 但要说一声，别让用户以为没反应
            Log.d("ledao", "进度条弹不出来：" + t);
            Toast.makeText(act, "下载中，进度条没弹出来，下好会叫系统安装器", Toast.LENGTH_LONG).show();
        }

        new Thread(() -> {
            String err = null;
            boolean ok = false;
            final long t0 = System.currentTimeMillis();
            try {
                if (!dir.exists() && !dir.mkdirs()) {
                    err = "建不出下载目录，空间可能满了";
                } else if (out.exists() && out.length() > 0
                        && (!hasSha || m.sha.equalsIgnoreCase(shaOf(out)))) {
                    // 上次已经下好、而且校验过 → 不再重下（比如刚被系统拦去开权限，回来再点一次）
                    ui(act, pd, "包已经下好了，直接装…", -1);
                    ok = true;
                } else {
                    if (out.exists()) out.delete();
                    final int n = m.urls == null ? 0 : m.urls.size();
                    for (int i = 0; i < n; i++) {
                        if (abort[0]) { err = "已取消"; break; }
                        if (System.currentTimeMillis() - t0 > BUDGET_MS) {
                            err = "太慢了，已停（超过 " + (BUDGET_MS / 1000) + " 秒）";
                            break;
                        }
                        final String raw = m.urls.get(i);
                        final String host = Cloud.host(raw);
                        final String pos = "（第 " + (i + 1) + "/" + n + " 个源）";
                        ui(act, pd, "正在连接 " + host + pos, -1);
                        HttpURLConnection c = null;
                        InputStream in = null;
                        FileOutputStream fo = null;
                        try {
                            c = (HttpURLConnection) new URL(Cloud.encodeUrl(raw)).openConnection();
                            c.setConnectTimeout(CONNECT_MS);
                            c.setReadTimeout(READ_MS);
                            c.setInstanceFollowRedirects(true);
                            c.setRequestProperty("User-Agent", "ledao-helper");
                            int code = c.getResponseCode();
                            if (code != 200) {
                                err = host + " 回 " + code;
                                continue;
                            }
                            long total = m.size > 0 ? m.size : c.getContentLength();
                            in = c.getInputStream();
                            fo = new FileOutputStream(out);
                            byte[] buf = new byte[8192];
                            long got = 0;
                            int rd, lastPct = -1;
                            while ((rd = in.read(buf)) > 0) {
                                if (abort[0]) { err = "已取消"; break; }
                                fo.write(buf, 0, rd);
                                got += rd;
                                if (total > 0) {
                                    int pct = (int) (got * 100 / total);
                                    if (pct != lastPct) {
                                        lastPct = pct;
                                        ui(act, pd, String.format(Locale.US, "%s · %d%%（%.1f / %.1f MB）",
                                                host, pct, got / 1048576.0, total / 1048576.0), pct);
                                    }
                                } else {
                                    ui(act, pd, String.format(Locale.US, "%s · 已下 %.1f MB",
                                            host, got / 1048576.0), -1);
                                }
                            }
                            close(fo); fo = null;
                            close(in); in = null;
                            if (abort[0]) break;
                            if (total > 0 && got != total) {
                                err = host + " 只下到 " + got + " / " + total + " 字节";
                                out.delete();
                                continue;
                            }
                            if (got <= 0) {
                                err = host + " 回来是空的";
                                out.delete();
                                continue;
                            }
                            if (hasSha && !m.sha.equalsIgnoreCase(shaOf(out))) {
                                err = host + " 下来的包校验不一致";
                                out.delete();
                                continue;
                            }
                            ok = true;
                            break;
                        } catch (Throwable t) {
                            err = host + "：" + simple(t);
                            Log.d("ledao", "下载失败 " + raw + " → " + t);
                            if (out.exists()) out.delete();
                        } finally {
                            close(fo);
                            close(in);
                            try { if (c != null) c.disconnect(); } catch (Throwable ignore) { }
                        }
                    }
                }
            } catch (Throwable t) {
                err = simple(t);
                Log.d("ledao", "下载线程炸了：" + t);
            }

            final boolean got = ok;
            final String e = err == null ? "（没有可用的源）" : err;
            act.runOnUiThread(() -> {
                try { pd.dismiss(); } catch (Throwable ignore) { }
                if (act.isFinishing() || act.isDestroyed()) return;
                if (!got) {
                    fail(act, m, e, firstUrl);
                    return;
                }
                install(act, out, hasSha);
            });
        }, "ledao-dl").start();
    }

    /**
     * ★ v1.0.66：下载失败的那张弹窗 —— 必须给出口。
     *
     * <p>以前只有一句 Toast（"换个时间再试，或者点弹窗里那个「去仓库看看」"），
     * 可那个弹窗早就关了，用户手上什么键都没有 —— 于是"无法更新"。
     * 现在三颗键：重试 / 用浏览器下载 / 关闭。
     */
    private static void fail(final Activity act, final Cloud.M m, String why, final String firstUrl) {
        StringBuilder sb = new StringBuilder();
        sb.append("没下下来：").append(why).append("\n\n")
                .append("试过的源都在清单里（Gitee 优先，国内一般只有它能通）。")
                .append("换一个时间、连上 WiFi 再点一次通常就好了。")
                .append("\n\n也可以直接让浏览器下 —— 安装包和清单在同一个仓库，")
                .append("下完点开照样是覆盖安装，身份和设置都不会丢。");
        AlertDialog.Builder b = new AlertDialog.Builder(act)
                .setTitle("没下下来 v" + m.name)
                .setMessage(sb.toString())
                .setCancelable(true)
                .setPositiveButton("重试", (d, w) -> download(act, m))
                .setNegativeButton("关闭", null);
        if (firstUrl != null && firstUrl.length() > 0) {
            b.setNeutralButton("用浏览器下载", (d, w) -> openUrl(act, firstUrl));
        }
        try {
            b.show();
        } catch (Throwable t) {
            Toast.makeText(act, "下载失败（" + why + "）—— 过会儿再试，或用浏览器打开仓库下载",
                    Toast.LENGTH_LONG).show();
        }
    }

    // ==================================================================
    //  三、交给系统安装器
    // ==================================================================

    /**
     * @param verified 有没有做过 sha256 校验（只影响界面上的说法，不影响安装）
     */
    static void install(Activity act, File apk, boolean verified) {
        if (!apk.exists() || !ApkProvider.validName(apk.getName())) {
            Toast.makeText(act, "安装包名字不对或没下完，已放弃", Toast.LENGTH_LONG).show();
            return;
        }
        // Android 8+：装非市场应用要用户本人授权。我们只能把他送到那个开关前。
        if (Build.VERSION.SDK_INT >= 26) {
            boolean can;
            try {
                can = act.getPackageManager().canRequestPackageInstalls();
            } catch (Throwable t) {
                can = true;
            }
            if (!can) {
                Toast.makeText(act, "还差一步：在系统设置里把「允许安装未知应用」给助手打开，"
                        + "然后回来再点一次「立即更新」（包已经下好了，不用重下）",
                        Toast.LENGTH_LONG).show();
                try {
                    act.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + act.getPackageName())));
                } catch (Throwable t) {
                    try {
                        act.startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS));
                    } catch (Throwable ignore) { }
                }
                return;
            }
        }
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(ApkProvider.uriOf(apk.getName()), MIME);
        // 没有这个 flag，安装器读不到 content://（它就是靠这一次临时授权拿到流的）
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            act.startActivity(i);
            if (verified) {
                Toast.makeText(act, "已校验通过，接着在系统弹窗里点「安装」", Toast.LENGTH_LONG).show();
            }
        } catch (Throwable t) {
            Log.d("ledao", "安装失败：" + t);
            try {
                new AlertDialog.Builder(act)
                        .setTitle("装不起来")
                        .setMessage("系统安装器叫不出来（" + t + "）。\n\n"
                                + "包已经下好在手机里了。要么重启手机再点一次「立即更新」，"
                                + "要么用文件夹里这份 APK 手动装：设置 → 应用 → 助手 → 存储 → 缓存里有它。")
                        .setPositiveButton("知道了", null)
                        .show();
            } catch (Throwable ignore) {
                Toast.makeText(act, "叫不起系统安装器：" + t, Toast.LENGTH_LONG).show();
            }
        }
    }

    // ==================================================================
    //  小工具
    // ==================================================================

    /**
     * ★ v1.0.66：进度条消息。{@code pct < 0} 表示"这一步没有百分比"，不改进度条数值。
     * 一切都吞异常 —— 对话框可能已经被用户关掉、Activity 可能已经没了，
     * 这时候抛一个 BadToken 出来只会把下载线程带死（旧代码就是这么卡住的）。
     */
    private static void ui(final Activity act, final ProgressDialog pd, final String msg, final int pct) {
        if (act == null || pd == null) return;
        try {
            act.runOnUiThread(() -> {
                try {
                    if (pct >= 0) pd.setProgress(pct);
                    pd.setMessage(msg);
                } catch (Throwable ignore) { }
            });
        } catch (Throwable ignore) { }
    }

    private static void close(java.io.Closeable c) {
        try { if (c != null) c.close(); } catch (Throwable ignore) { }
    }

    /** 异常压成一句话：类名 + 消息，够写在弹窗里，也不用暴露栈。 */
    private static String simple(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        String n = t.getClass().getSimpleName();
        if (m == null || m.trim().length() == 0) return n;
        return n + "：" + (m.length() > 90 ? m.substring(0, 90) + "…" : m);
    }

    /** 读本机 APK 的 versionName（只用于弹窗里那句"当前 vX"）。 */
    static String verName(Activity act) {
        try {
            return act.getPackageManager().getPackageInfo(act.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    /** public 是为了让 work/looptest/CloudTest 能在没有手机的情况下断言它（纯运算）。 */
    public static String mb(long bytes) {
        if (bytes <= 0) return "大小未知";
        return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
    }

    /** 文件名里只留安全字符（清单里的 name 是外部输入，不能直接拼路径）。 */
    public static String safe(String s) {
        if (s == null) return "x";
        String r = s.replaceAll("[^0-9A-Za-z._-]", "");
        return r.length() == 0 ? "x" : r;
    }

    /** 文件 sha256（小写十六进制）。读不出来返回空串 —— 调用方按"校验不通过"处理。 */
    public static String shaOf(File f) {
        InputStream in = null;
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            in = new java.io.FileInputStream(f);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) d.update(buf, 0, n);
            byte[] b = d.digest();
            StringBuilder sb = new StringBuilder(b.length * 2);
            for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 0xFF));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignore) { }
        }
    }

    static void openUrl(Activity act, String url) {
        try {
            act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Throwable t) {
            Toast.makeText(act, "没有能打开网页的应用", Toast.LENGTH_SHORT).show();
        }
    }
}
