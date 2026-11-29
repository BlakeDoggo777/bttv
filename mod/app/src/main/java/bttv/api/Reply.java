package bttv.api;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import java.lang.reflect.Field;

import bttv.Data;

/**
 * Hold a chat message to reply to it.
 *
 * The Twitch version this mod is built on has no reply feature: holding a message only copies
 * it. This adds a small menu (Reply / Copy) in its place. Reply puts "@name " into the chat
 * input using Twitch's own mention request, and remembers which message it was for. When that
 * message is then sent over the Kotlin chat connection, the IRC line gets Twitch's
 * reply-parent-msg-id tag, which makes it a real threaded reply. On the older native chat
 * connection the line can't be tagged, so it goes out as a plain @mention.
 *
 * Every entry point falls back to Twitch's original behaviour if anything goes wrong.
 */
public final class Reply {
    private static final String TAG = "LBTTVReply";

    private static final String APPEND_MENTION_CLASS =
            "tv.twitch.android.shared.messageinput.pub.ChatMessageInputRequest$AppendMentionedUserName";
    private static final String DATA_UPDATER_CLASS = "tv.twitch.android.core.data.source.DataUpdater";

    /** A reply the user started is forgotten after this long. */
    private static final long PENDING_TTL_MS = 5 * 60 * 1000;
    /** The chat library builds each outgoing line twice (send + local echo). */
    private static final long SAME_LINE_WINDOW_MS = 5000;

    private static final Object LOCK = new Object();

    // the message under the user's finger, set right before Twitch dispatches the long-press
    private static String pressedMessageId;
    private static String pressedLogin;
    private static String pressedDisplayName;

    // the reply the user started from the menu
    private static String pendingParentId;
    private static String pendingPrefix;
    private static int pendingChannel;
    private static long pendingSince;

    // the last line that was tagged, so the second build of the same line gets the same answer
    private static String lastLine;
    private static String lastLineTagged;
    private static long lastLineAt;

    private Reply() {
    }

    /** Called by the chat item's long-press listener with the MessageRecyclerItem being held. */
    public static void onLongPress(Object messageItem) {
        try {
            String id = stringField(messageItem, "messageId");
            String login = stringField(messageItem, "username");
            String display = stringField(messageItem, "displayName");
            synchronized (LOCK) {
                pressedMessageId = id;
                pressedLogin = isEmpty(login) ? display : login;
                pressedDisplayName = isEmpty(display) ? login : display;
            }
        } catch (Throwable t) {
            Log.e(TAG, "onLongPress", t);
            synchronized (LOCK) {
                pressedMessageId = null;
            }
        }
    }

    /**
     * Called by ChatViewPresenter where it would copy the held message.
     *
     * @return true if the menu was shown; false to let Twitch copy the message as before
     */
    public static boolean onMessageLongPress(final Activity activity, final Object inputRequestUpdater,
                                             final String messageId, final String rawMessage) {
        try {
            if (activity == null || inputRequestUpdater == null || messageId == null) {
                return false;
            }
            if (Looper.myLooper() != Looper.getMainLooper() || activity.isFinishing() || activity.isDestroyed()) {
                return false;
            }
            final String login;
            final String display;
            synchronized (LOCK) {
                if (!messageId.equals(pressedMessageId)) {
                    return false;
                }
                login = pressedLogin;
                display = pressedDisplayName;
            }
            if (isEmpty(login) || !isValidParentId(messageId) || !isValidLogin(login)) {
                return false;
            }

            CharSequence[] items = new CharSequence[] { "Reply to @" + display, "Copy message" };
            new AlertDialog.Builder(activity)
                    .setItems(items, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            try {
                                if (which == 0) {
                                    startReply(inputRequestUpdater, messageId, login);
                                } else {
                                    copy(activity, rawMessage);
                                }
                            } catch (Throwable t) {
                                Log.e(TAG, "menu action failed", t);
                            }
                        }
                    })
                    .show();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "onMessageLongPress", t);
            return false;
        }
    }

    private static void startReply(Object inputRequestUpdater, String messageId, String login) throws Exception {
        // same request Twitch sends for "mention" in the user card: appends "@name " and opens the keyboard
        Object request = Class.forName(APPEND_MENTION_CLASS).getConstructor(String.class).newInstance(login);
        Class.forName(DATA_UPDATER_CLASS).getMethod("pushUpdate", Object.class).invoke(inputRequestUpdater, request);
        synchronized (LOCK) {
            pendingParentId = messageId;
            pendingPrefix = "@" + login + " ";
            pendingChannel = Data.currentBroadcasterId;
            pendingSince = SystemClock.elapsedRealtime();
        }
    }

    private static void copy(Activity activity, String rawMessage) {
        if (rawMessage == null) {
            return;
        }
        ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) {
            return;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("chat message", rawMessage));
        if (Build.VERSION.SDK_INT < 33) { // Android 13+ shows its own "copied" confirmation
            Toast.makeText(activity, "Message copied", Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * Called by IrcWriter with the line it is about to hand to the chat socket, e.g.
     * ":me!me@me.tmi.twitch.tv PRIVMSG #channel :@name hello".
     *
     * If the user started a reply and the message still begins with the "@name " that Reply put
     * there, returns "@reply-parent-msg-id=ID PRIVMSG #channel :hello": Twitch's reply tag in
     * front, and the mention removed because Twitch adds it to replies itself. Otherwise returns
     * the line unchanged.
     */
    public static String tagOutgoing(String line) {
        if (line == null) {
            return null;
        }
        try {
            synchronized (LOCK) {
                long now = SystemClock.elapsedRealtime();
                if (line.equals(lastLine) && now - lastLineAt < SAME_LINE_WINDOW_MS) {
                    return lastLineTagged;
                }
                if (pendingParentId == null) {
                    return line;
                }
                String parentId = pendingParentId;
                String prefix = pendingPrefix;
                boolean live = now - pendingSince < PENDING_TTL_MS && pendingChannel == Data.currentBroadcasterId;

                int command;
                if (line.startsWith("PRIVMSG #")) {
                    command = 0;
                } else {
                    int at = line.indexOf(" PRIVMSG #");
                    command = at < 0 ? -1 : at + 1;
                }
                int contentAt = command < 0 ? -1 : line.indexOf(" :", command);
                if (contentAt < 0) {
                    return line;
                }
                // any chat message uses up the pending reply, whether or not it turns out to be one
                pendingParentId = null;
                pendingPrefix = null;
                if (!live) {
                    return line;
                }
                String content = line.substring(contentAt + 2);
                if (!content.startsWith(prefix)) {
                    return line;
                }
                String body = content.substring(prefix.length()).trim();
                if (body.isEmpty()) {
                    return line;
                }
                // Same shape as Twitch's documented reply line: tags, then the command. The
                // ":me!me@me.tmi.twitch.tv" source in front of the command is dropped; the server
                // ignores it anyway.
                String tagged = "@reply-parent-msg-id=" + parentId + " "
                        + line.substring(command, contentAt + 2) + body;
                lastLine = line;
                lastLineTagged = tagged;
                lastLineAt = now;
                return tagged;
            }
        } catch (Throwable t) {
            Log.e(TAG, "tagOutgoing", t);
            return line;
        }
    }

    /** Message ids are UUIDs; anything else must never reach the IRC line. */
    static boolean isValidParentId(String id) {
        if (id == null || id.length() < 8 || id.length() > 64) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /** Twitch logins and display names never contain whitespace or control characters. */
    static boolean isValidLogin(String login) {
        if (isEmpty(login) || login.length() > 64) {
            return false;
        }
        for (int i = 0; i < login.length(); i++) {
            char c = login.charAt(i);
            if (c <= ' ' || c == 0x7f) {
                return false;
            }
        }
        return true;
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    private static String stringField(Object target, String name) throws Exception {
        if (target == null) {
            return null;
        }
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        Object value = field.get(target);
        return value instanceof String ? (String) value : null;
    }
}
