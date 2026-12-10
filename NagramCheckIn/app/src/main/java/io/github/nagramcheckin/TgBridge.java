package io.github.nagramcheckin;

import android.content.Context;
import android.content.SharedPreferences;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 与宿主（Nagram / Telegram）交互的唯一出口，全部是反射 + 裸 TL 请求。
 *
 * <p>为什么不用 SendMessagesHelper？宿主经过 R8 混淆，类名被改成 {@code n00}、方法名也被
 * 改成 {@code a/b/c…}（只有 {@code ApplicationLoader}、{@code MediaController} 这类被
 * keep 规则保住的类名还在），靠类名反射根本拿不到它。裸 TL 只依赖 tgnet 里没被混淆的
 * 稳定符号：{@code TLRPC$TL_messages_sendMessage} 与 {@code ConnectionsManager}。</p>
 *
 * <p>多账号是这一版的重点。一套 Telegram 客户端里每个账号槽（account slot）都有自己的
 * access_hash 和会话，用 0 号槽发到 1 号槽的群，要么直接 RPC 403，要么发进一个你根本没在
 * 看的会话。所以这里做了三件事：</p>
 * <ul>
 *   <li>peer 缓存按「条目 + 账号」分开存，避免拿 A 号的 access_hash 去 B 号发；</li>
 *   <li>条目可以指定账号，也可以选「自动」：先试配置的号，不行就换另一个已登录的号；</li>
 *   <li>发完用 {@code messages.getHistory} 回查这条是否真的在群记录里（{@link Result#verified}），
 *       免得把「RPC 成功」当成「群里真的有了」。</li>
 * </ul>
 */
final class TgBridge {

    static final class Result {
        boolean ok;
        String error;
        /** 解析出来的 peer 标识，成功后按账号持久化，下次免查 */
        String peerSpec;
        /** FLOOD_WAIT 秒数，>0 表示要等这么久再试 */
        int floodWait;
        /** 实际发出去的账号槽；-1 表示没发出去 */
        int account = -1;
        /** 附注，例如「账号 2 能发，已自动换号」 */
        String note = "";
        /** 发完之后用 messages.getHistory 在群里查到了这条 */
        boolean verified;
        /** 内部用：核实时要复用同一个 peer */
        Object peer;
    }

    private static final SecureRandom RND = new SecureRandom();
    private static final String TL = "org.telegram.tgnet.TLRPC$";
    /** 宿主主配置（account 0 的那份），里面记着当前登录了哪几个账号槽。 */
    private static final String HOST_PREFS = "mainconfig";
    private static final String KEY_ACTIVE = "active_accounts";

    /** 出现这些错误说明「这个账号在这个会话里发不了」，值得换个账号再试。 */
    private static final String[] SWITCHABLE = {
            "CHAT_WRITE_FORBIDDEN", "USER_NOT_PARTICIPANT", "USER_BANNED_IN_CHANNEL",
            "CHAT_ADMIN_REQUIRED", "CHANNEL_PRIVATE", "CHANNEL_INVALID", "CHAT_FORBIDDEN",
            "PEER_ID_INVALID", "CHAT_RESTRICTED", "CHAT_SEND_PLAIN_FORBIDDEN", "CHAT_WRITE_FORBIDDEN",
            "找不到会话", "RPC 400", "RPC 403", "RPC 406"
    };

    private TgBridge() {
    }

    // ────────────────────────────── 对外主流程 ──────────────────────────────

    /**
     * 发一条签到指令。会依次尝试「配置的账号 → 其它已登录账号」，成功后回查群里是否真有这条。
     *
     * @param state 宿主进程内的状态 prefs，用来按账号缓存 peer 解析结果
     */
    static Result send(Context ctx, ClassLoader cl, SharedPreferences state, Target t) {
        int used = -1;
        if (state != null) {
            try {
                used = state.getInt("used_" + t.id, -1);
            } catch (Throwable ignored) {
            }
        }
        int[] cands = candidates(ctx, t.account, used);
        Result last = null;
        for (int i = 0; i < cands.length; i++) {
            int acc = cands[i];
            String cached = "";
            if (state != null) {
                try {
                    cached = state.getString(peerKey(t.id, acc), "");
                } catch (Throwable ignored) {
                }
            }
            Result r = attempt(cl, t, cached == null ? "" : cached, acc);
            r.account = acc;

            if (r.ok) {
                if (i > 0) {
                    r.note = "账号 " + (cands[0] + 1) + " 发不进去，自动换成账号 " + (acc + 1);
                }
                if (state != null && r.peerSpec != null && r.peerSpec.length() > 0) {
                    try {
                        state.edit()
                                .putString(peerKey(t.id, acc), r.peerSpec)
                                .putInt("acc_" + t.id, acc)
                                .apply();
                    } catch (Throwable ignored) {
                    }
                }
                r.verified = verify(cl, acc, r.peer, t.command);
                return r;
            }

            last = r;
            if (r.floodWait > 0) return r;
            if (!switchable(r.error)) return r;
        }
        return last;
    }

    /** 试一次，不做任何换号逻辑。 */
    private static Result attempt(ClassLoader cl, Target t, String cachedSpec, int account) {
        Result r = new Result();
        String spec = cachedSpec;
        Object peer = null;

        if (spec != null && spec.length() > 0) {
            peer = buildPeer(cl, spec);
        }
        if (peer == null) {
            Object[] pr = resolve(cl, t.target, account);
            if (pr != null) {
                peer = pr[0];
                spec = (String) pr[1];
            }
        }
        if (peer == null) {
            r.error = "找不到会话「" + t.target + "」（账号 " + (account + 1)
                    + " 里没有这个会话，可能这个号没加过它）";
            return r;
        }

        try {
            Object req = newTl(cl, TL + "TL_messages_sendMessage");
            setField(req, "peer", peer);
            setField(req, "message", t.command);
            setField(req, "random_id", Long.valueOf(RND.nextLong()));

            Object[] resp = awaitRpc(cl, account, req, 20000L);
            if (resp[1] != null) {
                r.floodWait = floodWaitOf(resp[1]);
                r.error = errorText(resp[1]);
                return r;
            }
            if (resp[0] == null) {
                r.error = "请求超时（无响应）";
                return r;
            }
            r.ok = true;
            r.peerSpec = spec;
            r.peer = peer;
            return r;
        } catch (Throwable e) {
            r.error = e.getClass().getSimpleName() + ": " + e.getMessage();
            return r;
        }
    }

    /**
     * 发完回查：拉会话最近 5 条，看有没有「自己发的、内容一致」的那条。
     * 这只是核对，不是发送，失败不影响已发出去的消息。
     */
    static boolean verify(ClassLoader cl, int account, Object peer, String text) {
        if (peer == null || text == null || text.trim().length() == 0) return false;
        try {
            Object req = newTl(cl, TL + "TL_messages_getHistory");
            setField(req, "peer", peer);
            setField(req, "limit", Integer.valueOf(5));
            setField(req, "offset_id", Integer.valueOf(0));
            setField(req, "offset_date", Integer.valueOf(0));
            setField(req, "add_offset", Integer.valueOf(0));
            setField(req, "max_id", Integer.valueOf(0));
            setField(req, "min_id", Integer.valueOf(0));
            setField(req, "hash", Long.valueOf(0L));

            Object[] resp = awaitRpc(cl, account, req, 12000L);
            if (resp[0] == null) return false;

            List<?> list = asList(get(resp[0], "messages"));
            if (list == null) return false;

            String want = text.trim();
            for (Object m : list) {
                if (m == null) continue;
                Object out = get(m, "out");
                if (!(out instanceof Boolean) || !((Boolean) out).booleanValue()) continue;
                Object body = get(m, "message");
                if (body instanceof String && ((String) body).trim().equals(want)) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // ────────────────────────────── 账号槽 ──────────────────────────────

    /**
     * 候选账号顺序：
     * <ol>
     *   <li>条目显式指定的号；</li>
     *   <li>这条上次发送成功用的号——后台到点发的时候，界面上选中的号可能是任意一个，
     *       跟着上次成功的号才稳定，不会早上八点因为你切了账号就发错人；</li>
     *   <li>Nagram 当前选中的号（首次发送时用这个，最符合直觉）；</li>
     *   <li>其余已登录的号，兜底。</li>
     * </ol>
     */
    static int[] candidates(Context ctx, int configured, int used) {
        List<Integer> list = new ArrayList<>();
        if (configured >= 0) list.add(Integer.valueOf(configured));
        if (used >= 0 && !list.contains(Integer.valueOf(used))) list.add(Integer.valueOf(used));
        int sel = selectedAccount(ctx);
        if (sel >= 0 && !list.contains(Integer.valueOf(sel))) list.add(Integer.valueOf(sel));
        for (int a : activeAccounts(ctx)) {
            if (!list.contains(Integer.valueOf(a))) list.add(Integer.valueOf(a));
        }
        if (list.isEmpty()) list.add(Integer.valueOf(0));
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.get(i).intValue();
        return out;
    }

    /**
     * Nagram 当前选中的账号槽。用户切账号时它跟着变：host 把它存在 userconf 里
     * （Nagram 把文件名写成了 userconfing，官方客户端叫 userconf，两个都试一遍）。
     *
     * @return 选中槽；读不到返回 -1
     */
    static int selectedAccount(Context ctx) {
        for (String name : new String[]{"userconfing", "userconf"}) {
            try {
                SharedPreferences p = ctx.getSharedPreferences(name, Context.MODE_PRIVATE);
                if (!p.contains("selectedAccount")) continue;
                int v = p.getInt("selectedAccount", -1);
                if (v >= 0 && v < 10) return v;
            } catch (Throwable ignored) {
            }
        }
        return -1;
    }

    /** 宿主 mainconfig 里的 active_accounts（形如 "0,1"），拿不到就当只有 0 号槽。 */
    static int[] activeAccounts(Context ctx) {
        List<Integer> out = new ArrayList<>();
        try {
            SharedPreferences p = ctx.getSharedPreferences(HOST_PREFS, Context.MODE_PRIVATE);
            String v = p.getString(KEY_ACTIVE, "");
            if (v != null) {
                for (String s : v.split(",")) {
                    String q = s.trim();
                    if (q.length() == 0) continue;
                    int a = Integer.parseInt(q);
                    if (a >= 0 && a < 10) out.add(Integer.valueOf(a));
                }
            }
        } catch (Throwable ignored) {
        }
        if (out.isEmpty()) out.add(Integer.valueOf(0));
        int[] r = new int[out.size()];
        for (int i = 0; i < r.length; i++) r[i] = out.get(i).intValue();
        return r;
    }

    private static String peerKey(String id, int account) {
        return "peer_" + id + "_" + account;
    }

    private static boolean switchable(String err) {
        if (err == null) return true;
        for (String k : SWITCHABLE) {
            if (err.contains(k)) return true;
        }
        return false;
    }

    // ────────────────────────────── 会话解析 ──────────────────────────────

    private static Object[] resolve(ClassLoader cl, String raw, int account) {
        String s = normalize(raw);
        if (s.length() == 0) return null;
        try {
            if (isNumeric(s)) return resolveById(cl, s, account);
            return resolveByUsername(cl, s, account);
        } catch (Throwable e) {
            return null;
        }
    }

    static String normalize(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int p = s.indexOf("://");
        if (p >= 0) s = s.substring(p + 3);
        String lower = s.toLowerCase(Locale.ROOT);
        for (String host : new String[]{"www.t.me/", "t.me/", "telegram.me/", "telegram.dog/"}) {
            if (lower.startsWith(host)) {
                s = s.substring(host.length());
                break;
            }
        }
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        int h = s.indexOf('#');
        if (h >= 0) s = s.substring(0, h);
        while (s.startsWith("@")) s = s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s.trim();
    }

    private static boolean isNumeric(String s) {
        int start = s.startsWith("-") ? 1 : 0;
        if (s.length() <= start) return false;
        for (int i = start; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }

    /** @username / t.me 链接 → contacts.resolveUsername。 */
    private static Object[] resolveByUsername(ClassLoader cl, String name, int account) throws Exception {
        Object req = newTl(cl, TL + "TL_contacts_resolveUsername");
        setField(req, "username", name);

        Object[] resp = awaitRpc(cl, account, req, 15000L);
        if (resp[0] == null) return null;

        Object r = resp[0];
        List<?> chats = asList(get(r, "chats"));
        if (chats != null) {
            for (Object c : chats) {
                String spec = specOfChat(c);
                if (spec != null) {
                    Object peer = buildPeer(cl, spec);
                    if (peer != null) return new Object[]{peer, spec};
                }
            }
        }
        List<?> users = asList(get(r, "users"));
        if (users != null) {
            for (Object u : users) {
                String spec = specOfUser(u);
                if (spec != null) {
                    Object peer = buildPeer(cl, spec);
                    if (peer != null) return new Object[]{peer, spec};
                }
            }
        }
        return null;
    }

    /** 数字 id（-100… 超级群 / -… 普通群 / 正数用户或机器人）→ 查宿主缓存。 */
    private static Object[] resolveById(ClassLoader cl, String s, int account) throws Exception {
        long did = Long.parseLong(s);
        if (did >= 0) {
            Object user = callGet(cl, account, "getUser", did);
            if (user != null) {
                long ah = getLong(user, "access_hash");
                if (ah != 0) {
                    String spec = "user:" + did + ":" + ah;
                    return new Object[]{buildPeer(cl, spec), spec};
                }
            }
            Object ip = getInputPeer(cl, user);
            return ip == null ? null : new Object[]{ip, null};
        }

        long raw = -did;
        boolean supergroup = raw > 1000000000000L;
        long bare = supergroup ? raw - 1000000000000L : raw;

        Object chat = callGet(cl, account, "getChat", bare);
        if (chat != null) {
            String cn = chat.getClass().getName();
            if (cn.endsWith("TL_channel")) {
                long ah = getLong(chat, "access_hash");
                if (ah != 0) {
                    String spec = "channel:" + bare + ":" + ah;
                    return new Object[]{buildPeer(cl, spec), spec};
                }
            } else if (cn.endsWith("TL_chat")) {
                String spec = "chat:" + bare;
                return new Object[]{buildPeer(cl, spec), spec};
            }
        }
        Object ip = getInputPeer(cl, chat);
        return ip == null ? null : new Object[]{ip, null};
    }

    private static String specOfChat(Object c) {
        if (c == null) return null;
        long id = getLong(c, "id");
        if (id == 0) return null;
        String cn = c.getClass().getName();
        if (cn.endsWith("TL_channel")) {
            long ah = getLong(c, "access_hash");
            return ah == 0 ? null : "channel:" + id + ":" + ah;
        }
        if (cn.endsWith("TL_chat")) {
            return "chat:" + id;
        }
        return null;
    }

    private static String specOfUser(Object u) {
        if (u == null) return null;
        long id = getLong(u, "id");
        long ah = getLong(u, "access_hash");
        if (id == 0 || ah == 0) return null;
        return "user:" + id + ":" + ah;
    }

    private static Object buildPeer(ClassLoader cl, String spec) {
        if (spec == null) return null;
        try {
            String[] p = spec.split(":");
            if (p.length < 2) return null;
            if ("channel".equals(p[0]) && p.length >= 3) {
                Object ip = newTl(cl, TL + "TL_inputPeerChannel");
                setField(ip, "channel_id", Long.valueOf(Long.parseLong(p[1])));
                setField(ip, "access_hash", Long.valueOf(Long.parseLong(p[2])));
                return ip;
            }
            if ("chat".equals(p[0])) {
                Object ip = newTl(cl, TL + "TL_inputPeerChat");
                setField(ip, "chat_id", Long.valueOf(Long.parseLong(p[1])));
                return ip;
            }
            if ("user".equals(p[0]) && p.length >= 3) {
                Object ip = newTl(cl, TL + "TL_inputPeerUser");
                setField(ip, "user_id", Long.valueOf(Long.parseLong(p[1])));
                setField(ip, "access_hash", Long.valueOf(Long.parseLong(p[2])));
                return ip;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ────────────────────────────── RPC ──────────────────────────────

    private static Object[] awaitRpc(ClassLoader cl, int account, Object req, long timeoutMs) throws Exception {
        Class<?> tlObject = cls(cl, "org.telegram.tgnet.TLObject");
        Class<?> rd = cls(cl, "org.telegram.tgnet.RequestDelegate");

        final CountDownLatch latch = new CountDownLatch(1);
        final Object[] holder = new Object[2];

        Object delegate = Proxy.newProxyInstance(cl, new Class<?>[]{rd}, (proxy, method, args) -> {
            if ("run".equals(method.getName()) && args != null && args.length >= 2) {
                holder[0] = args[0];
                holder[1] = args[1];
                latch.countDown();
            }
            return null;
        });

        Object cm = instanceOf(cl, "org.telegram.tgnet.ConnectionsManager", account);
        if (cm == null) throw new IllegalStateException("ConnectionsManager 不可用（宿主尚未初始化）");

        Method send = null;
        for (Method m : cm.getClass().getMethods()) {
            if (!"sendRequest".equals(m.getName())) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length != 2) continue;
            if (!pt[0].isAssignableFrom(tlObject) && !pt[0].getName().equals("org.telegram.tgnet.TLObject")) continue;
            if (!pt[1].isAssignableFrom(rd) && !pt[1].getName().equals("org.telegram.tgnet.RequestDelegate")) continue;
            send = m;
            break;
        }
        if (send == null) throw new NoSuchMethodException("ConnectionsManager.sendRequest");
        send.setAccessible(true);
        send.invoke(cm, req, delegate);

        latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        return holder;
    }

    private static int floodWaitOf(Object err) {
        try {
            if (getLong(err, "code") != 420) return 0;
            String text = String.valueOf(get(err, "text"));
            StringBuilder d = new StringBuilder();
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (Character.isDigit(c)) {
                    d.append(c);
                } else if (d.length() > 0) {
                    break;
                }
            }
            return d.length() == 0 ? 0 : Integer.parseInt(d.toString());
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String errorText(Object err) {
        try {
            long code = getLong(err, "code");
            String text = String.valueOf(get(err, "text"));
            return "RPC " + code + " " + text;
        } catch (Throwable t) {
            return String.valueOf(err);
        }
    }

    // ────────────────────────────── 宿主对象访问 ──────────────────────────────

    private static Object instanceOf(ClassLoader cl, String clsName, int account) throws Exception {
        Class<?> c = cls(cl, clsName);
        Method m = c.getMethod("getInstance", int.class);
        return m.invoke(null, Integer.valueOf(account));
    }

    private static Object callGet(ClassLoader cl, int account, String name, long id) {
        try {
            Object mc = instanceOf(cl, "org.telegram.messenger.MessagesController", account);
            Object r = callLong(mc, name, id);
            if (r != null) return r;
        } catch (Throwable ignored) {
        }
        try {
            Object ms = instanceOf(cl, "org.telegram.messenger.MessagesStorage", account);
            return callLong(ms, name, id);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object callLong(Object o, String name, long id) {
        if (o == null) return null;
        try {
            Method m = o.getClass().getMethod(name, Long.class);
            return m.invoke(o, Long.valueOf(id));
        } catch (Throwable ignored) {
        }
        try {
            Method m = o.getClass().getMethod(name, long.class);
            return m.invoke(o, Long.valueOf(id));
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object getInputPeer(ClassLoader cl, Object peerObj) {
        if (peerObj == null) return null;
        try {
            Class<?> mc = cls(cl, "org.telegram.messenger.MessagesController");
            Method m = mc.getMethod("getInputPeer", cls(cl, "org.telegram.tgnet.TLObject"));
            return m.invoke(null, peerObj);
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 账号槽是否处于登录状态（拿不到配置时一律当作可用，避免反射失败就不干活）。 */
    static boolean accountActive(Context ctx, int account) {
        for (int a : activeAccounts(ctx)) {
            if (a == account) return true;
        }
        return false;
    }

    // ────────────────────────────── 反射小工具 ──────────────────────────────

    static Class<?> cls(ClassLoader cl, String name) throws ClassNotFoundException {
        ClassLoader l = cl != null ? cl : TgBridge.class.getClassLoader();
        return Class.forName(name, false, l);
    }

    private static Object newTl(ClassLoader cl, String name) throws Exception {
        Class<?> c = cls(cl, name);
        Constructor<?> ctor = c.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    private static void setField(Object o, String name, Object v) throws Exception {
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(o, v);
                return;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(o.getClass().getName() + "." + name);
    }

    private static Object get(Object o, String name) {
        if (o == null) return null;
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static long getLong(Object o, String name) {
        Object v = get(o, name);
        return v instanceof Number ? ((Number) v).longValue() : 0L;
    }

    private static List<?> asList(Object o) {
        return o instanceof List ? (List<?>) o : null;
    }
}
