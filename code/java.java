package com.exteraplugins.unlinked_stickers;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.ActionBarMenuSubItem;
import org.telegram.ui.ActionBar.ActionBarPopupWindow;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.ContentPreviewViewer;
import org.telegram.ui.LaunchActivity;

public class Main {
    private static final String TAG = "UnlinkedStickers";
    private static final String PREFS_NAME = "unlinked_stickers_prefs";

    private static volatile boolean loaded = false;
    private static volatile boolean enabled = true;
    private static volatile int mode = 0; // 0 = always unlinked, 1 = default with pack
    private static volatile boolean showPreviewButton = true;
    private static volatile boolean blockRecents = true;

    private static final Set<Long> bypassSendWithPack = Collections.synchronizedSet(new HashSet<Long>());
    private static final Set<Long> bypassSendWithoutPack = Collections.synchronizedSet(new HashSet<Long>());
    private static final List<XC_MethodHook.Unhook> hooks = new ArrayList<XC_MethodHook.Unhook>();

    private static Field fCurrentDocument;
    private static Field fCurrentQuery;
    private static Field fDelegate;
    private static Field fParentObject;
    private static Field fPopupWindow;
    private static Field fPopupLayout;
    private static Field fResourcesProvider;

    public static void load() {
        if (loaded) return;
        loaded = true;
        pyFlushConfig();
        initReflection();
        hookContentPreviewViewer();
        hookMediaDataController();
        Log.d(TAG, "DEX loaded");
    }

    public static void unload() {
        for (XC_MethodHook.Unhook u : hooks) {
            try {
                u.unhook();
            } catch (Throwable ignored) {}
        }
        hooks.clear();
        bypassSendWithPack.clear();
        bypassSendWithoutPack.clear();
        loaded = false;
        Log.d(TAG, "DEX unloaded");
    }

    public static void pyFlushConfig() {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx == null) return;
            SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, 0);
            enabled = sp.getBoolean("enabled", true);
            mode = sp.getInt("mode", 0);
            showPreviewButton = sp.getBoolean("preview_btn", true);
            blockRecents = sp.getBoolean("block_recents", true);
        } catch (Throwable t) {
            Log.e(TAG, "pyFlushConfig error", t);
        }
    }

    public static int pyCheckAndConsumeBypass(long docId) {
        if (bypassSendWithPack.remove(docId)) return 1;
        if (bypassSendWithoutPack.remove(docId)) return 2;
        return 0;
    }

    private static void initReflection() {
        try {
            fCurrentDocument = ContentPreviewViewer.class.getDeclaredField("currentDocument");
            fCurrentDocument.setAccessible(true);
        } catch (Throwable ignored) {}
        try {
            fCurrentQuery = ContentPreviewViewer.class.getDeclaredField("currentQuery");
            fCurrentQuery.setAccessible(true);
        } catch (Throwable ignored) {}
        try {
            fDelegate = ContentPreviewViewer.class.getDeclaredField("delegate");
            fDelegate.setAccessible(true);
        } catch (Throwable ignored) {}
        try {
            fParentObject = ContentPreviewViewer.class.getDeclaredField("parentObject");
            fParentObject.setAccessible(true);
        } catch (Throwable ignored) {}
        try {
            fPopupWindow = ContentPreviewViewer.class.getDeclaredField("popupWindow");
            fPopupWindow.setAccessible(true);
        } catch (Throwable ignored) {}
        try {
            fPopupLayout = ContentPreviewViewer.class.getDeclaredField("popupLayout");
            fPopupLayout.setAccessible(true);
        } catch (Throwable ignored) {}
        try {
            fResourcesProvider = ContentPreviewViewer.class.getDeclaredField("resourcesProvider");
            fResourcesProvider.setAccessible(true);
        } catch (Throwable ignored) {}
    }

    private static int cachedSendIcon = -1;

    private static void hookContentPreviewViewer() {
        try {
            for (Method m : ContentPreviewViewer.class.getDeclaredMethods()) {
                final String mName = m.getName();
                if ("showMenuFor".equals(mName) || "open".equals(mName)) {
                    final long delayMs = "open".equals(mName) ? 880L : 40L;
                    hooks.add(XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        public void afterHookedMethod(MethodHookParam param) {
                            if (!enabled || !showPreviewButton) return;
                            final ContentPreviewViewer viewer = (ContentPreviewViewer) param.thisObject;
                            AndroidUtilities.runOnUIThread(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        addPreviewButton(viewer);
                                    } catch (Throwable t) {
                                        Log.e(TAG, "addPreviewButton error", t);
                                    }
                                }
                            }, delayMs);
                        }
                    }));
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "hookContentPreviewViewer failed", t);
        }
    }

    private static void hookMediaDataController() {
        try {
            for (Method m : MediaDataController.class.getDeclaredMethods()) {
                if ("addRecentSticker".equals(m.getName())) {
                    hooks.add(XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        public void beforeHookedMethod(MethodHookParam param) {
                            if (!enabled || !blockRecents) return;
                            if (param.args == null || param.args.length < 3) return;
                            if (param.args[2] == null || !param.args[2].getClass().getName().contains("Document")) return;
                            Object doc = param.args[2];
                            Object set = getInputStickerSetCompat(doc);
                            if (set == null || set.getClass().getName().toLowerCase().contains("inputstickersetempty")) {
                                param.setResult(null);
                            }
                        }
                    }));
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "hookMediaDataController failed", t);
        }
    }

    private static void addPreviewButton(final ContentPreviewViewer viewer) {
        if (viewer == null || !enabled || !showPreviewButton) return;
        try {
            if (fCurrentDocument == null) initReflection();
            if (fCurrentDocument == null) return;

            final Object document = fCurrentDocument.get(viewer);
            if (document == null) return;

            if (!isStickerDocCompat(document)) {
                return;
            }

            ActionBarPopupWindow popupWindow = fPopupWindow != null ? (ActionBarPopupWindow) fPopupWindow.get(viewer) : null;
            View menuView = popupWindow != null ? popupWindow.getContentView() : null;
            if (menuView == null && fPopupLayout != null) {
                menuView = (View) fPopupLayout.get(viewer);
            }
            if (!(menuView instanceof ViewGroup)) return;
            final ViewGroup menu = (ViewGroup) menuView;

            if (menu.findViewWithTag("unlinked_stickers_btn") != null) {
                return;
            }

            Theme.ResourcesProvider resProvider = fResourcesProvider != null ? (Theme.ResourcesProvider) fResourcesProvider.get(viewer) : null;

            int icon = cachedSendIcon;
            if (icon < 0) {
                icon = 0;
                try {
                    Context ctx = menu.getContext();
                    icon = ctx.getResources().getIdentifier("msg_send", "drawable", ctx.getPackageName());
                } catch (Throwable ignored) {}
                if (icon == 0) {
                    try {
                        Class<?> rDraw = Class.forName("org.telegram.messenger.R$drawable");
                        Field f = rDraw.getField("msg_send");
                        icon = f.getInt(null);
                    } catch (Throwable ignored) {}
                }
                cachedSendIcon = icon;
            }

            final boolean sendWithPack = (mode == 0);
            String text = getBtnText(sendWithPack);

            ActionBarMenuSubItem item = ActionBarMenuItem.addItem(menu, icon, text, false, resProvider);
            if (item != null) {
                item.setTag("unlinked_stickers_btn");
                item.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        doSendFromPreview(viewer, document, sendWithPack);
                    }
                });
            }
        } catch (Throwable t) {
            Log.e(TAG, "addPreviewButton failed", t);
        }
    }

    private static Object getInputStickerSetCompat(Object doc) {
        try {
            for (Method m : MessageObject.class.getMethods()) {
                if ("getInputStickerSet".equals(m.getName()) && m.getParameterTypes().length == 1
                        && m.getParameterTypes()[0].isInstance(doc)) {
                    return m.invoke(null, doc);
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean isStickerDocCompat(Object doc) {
        try {
            for (Method m : MessageObject.class.getMethods()) {
                String n = m.getName();
                Class<?>[] pt = m.getParameterTypes();
                if (("isStickerDocument".equals(n) || "isVideoSticker".equals(n))
                        && pt.length == 1 && pt[0].isInstance(doc)) {
                    if (Boolean.TRUE.equals(m.invoke(null, doc))) return true;
                } else if ("isAnimatedStickerDocument".equals(n)
                        && pt.length == 2 && pt[0].isInstance(doc) && pt[1] == boolean.class) {
                    if (Boolean.TRUE.equals(m.invoke(null, doc, Boolean.TRUE))) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static long getDocIdCompat(Object doc) {
        if (doc == null) return 0L;
        Class<?> c = doc.getClass();
        while (c != null && c != Object.class) {
            try {
                Field f = c.getDeclaredField("id");
                f.setAccessible(true);
                return f.getLong(doc);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    private static void doSendFromPreview(ContentPreviewViewer viewer, Object document, boolean sendWithPack) {
        try {
            long docId = getDocIdCompat(document);
            if (sendWithPack) {
                bypassSendWithPack.add(docId);
            } else {
                bypassSendWithoutPack.add(docId);
            }

            Object delegate = fDelegate != null ? fDelegate.get(viewer) : null;
            boolean canSend = false;
            if (delegate != null) {
                try {
                    Method mCan = delegate.getClass().getMethod("canSendSticker");
                    canSend = Boolean.TRUE.equals(mCan.invoke(delegate));
                } catch (Throwable ignored) {}
            }

            if (delegate != null && canSend) {
                String query = fCurrentQuery != null ? (String) fCurrentQuery.get(viewer) : null;
                Object parent = fParentObject != null ? fParentObject.get(viewer) : null;
                for (Method m : delegate.getClass().getMethods()) {
                    if ("sendSticker".equals(m.getName()) && m.getParameterTypes().length == 6) {
                        m.invoke(delegate, document, query, parent, Boolean.TRUE, Integer.valueOf(0), Integer.valueOf(0));
                        break;
                    }
                }
            } else {
                long dialogId = 0;
                if (delegate != null) {
                    try {
                        Method mDid = delegate.getClass().getMethod("getDialogId");
                        Object res = mDid.invoke(delegate);
                        if (res instanceof Number) dialogId = ((Number) res).longValue();
                    } catch (Throwable ignored) {}
                }
                if (dialogId == 0) {
                    BaseFragment last = LaunchActivity.getLastFragment();
                    if (last instanceof ChatActivity) {
                        dialogId = ((ChatActivity) last).getDialogId();
                    }
                }
                if (dialogId != 0) {
                    int account = UserConfig.selectedAccount;
                    SendMessagesHelper smh = SendMessagesHelper.getInstance(account);
                    for (Method m : smh.getClass().getMethods()) {
                        if ("sendSticker".equals(m.getName()) && m.getParameterTypes().length == 17) {
                            m.invoke(smh, document, null, Long.valueOf(dialogId), null, null, null, null, null,
                                    Boolean.TRUE, Integer.valueOf(0), Integer.valueOf(0), Boolean.FALSE, null, null,
                                    Integer.valueOf(0), Integer.valueOf(0), null);
                            break;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "doSendFromPreview error", t);
        } finally {
            try {
                viewer.closeWithMenu();
            } catch (Throwable t) {
                try {
                    Method mDismiss = ContentPreviewViewer.class.getDeclaredMethod("dismissPopupWindow");
                    mDismiss.setAccessible(true);
                    mDismiss.invoke(viewer);
                } catch (Throwable ignored) {}
            }
        }
    }

    private static String getBtnText(boolean sendWithPack) {
        boolean isRu = false;
        try {
            Locale loc = LocaleController.getInstance().getCurrentLocale();
            if (loc != null && "ru".equalsIgnoreCase(loc.getLanguage())) {
                isRu = true;
            }
        } catch (Throwable ignored) {}
        if (sendWithPack) {
            return isRu ? "Отправить со стикерпаком" : "Send with sticker pack";
        } else {
            return isRu ? "Отправить без стикерпака" : "Send without sticker pack";
        }
    }
}
