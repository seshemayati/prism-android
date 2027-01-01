package com.sepehr.prism.ui;

import com.sepehr.prism.R;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import com.sepehr.prism.data.Db;
import com.sepehr.prism.data.Models;
import com.sepehr.prism.data.SecretBox;
import com.sepehr.prism.data.Settings;
import com.sepehr.prism.data.Storage;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.send.LocalSend;
import com.sepehr.prism.send.SendEngine;
import com.sepehr.prism.send.SendForegroundService;
import com.sepehr.prism.util.Format;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Prism Send (upstream SendWindow): send files, folders and text to
 * devices nearby over the LocalSend protocol — Prism and LocalSend apps
 * alike. Listening runs while this screen is open or a transfer runs.
 */
public final class SendActivity extends Activity
        implements SendEngine.Listener {
    private static final int REQ_FILES = 7101;
    private static final int REQ_FOLDER_SEND = 7102;
    private static final int REQ_RECEIVE_FOLDER = 7103;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private I18n i18n;
    private Settings settings;
    private SendEngine engine;

    private LinearLayout headerBox, devicesBox, modeBox, stagedBox,
            transfersBox, messagesBox, historyBox, settingsBox;
    private LinearLayout filesArea, textArea;
    private EditText textInput;
    private TextView charCount, sendButton;
    private String mode = "files"; // files | text
    private final Set<String> selectedDevices = new HashSet<>();
    private final List<Staged> staged = new ArrayList<>();
    private final List<SendEngine.TextMessage> messages = new ArrayList<>();
    private boolean renderPending;
    private AlertDialog requestDialog;
    private String shownRequestId;
    private AlertDialog pinDialog;
    private String pinTransferId;

    private static final class Staged {
        SendEngine.OutItem item;
        String label;
        long size = -1;
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        i18n = I18n.get(this);
        settings = new Settings(this);
        engine = SendEngine.get(this);
        buildUi();
        engine.addListener(this);
        engine.setUiOpen(true);
        engine.start();
        SendForegroundService.start(this);
        SendEngine.IncomingRequest pending = engine.pendingRequest();
        if (pending != null) showRequest(pending);
        renderAll();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (requestDialog != null && requestDialog.isShowing()) requestDialog.dismiss();
        if (pinDialog != null && pinDialog.isShowing()) pinDialog.dismiss();
        engine.removeListener(this);
        engine.setUiOpen(false);
        if (!engine.anyActiveTransfer()) engine.stop();
        super.onDestroy();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.bg(this));
        LinearLayout bar = Ui.bar(this, i18n.t("Prism Send"),
                new View.OnClickListener() {
                    @Override public void onClick(View v) { finish(); }
                });
        bar.addView(Ui.badge(this, i18n.t("Beta"), Theme.accent(this), R.drawable.ic_sparkles));
        root.addView(bar);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(Ui.dp(this, 16), Ui.dp(this, 4),
                Ui.dp(this, 16), Ui.dp(this, 24));

        headerBox = section(content, i18n.t("This device"));
        devicesBox = section(content, i18n.t("Devices nearby"));

        content.addView(Ui.section(this, i18n.t("What to send")));
        LinearLayout compose = Ui.card(this);
        modeBox = new LinearLayout(this);
        modeBox.setOrientation(LinearLayout.HORIZONTAL);
        compose.addView(modeBox);
        filesArea = new LinearLayout(this);
        filesArea.setOrientation(LinearLayout.VERTICAL);
        LinearLayout pickRow = new LinearLayout(this);
        pickRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams prp = Ui.matchWrap();
        prp.topMargin = Ui.dp(this, 10);
        pickRow.setLayoutParams(prp);
        pickRow.addView(Ui.button(this, i18n.t("Choose files…"), R.drawable.ic_file_plus,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { pickFiles(); }
                }));
        TextView folderBtn = Ui.button(this, i18n.t("Choose folder…"), R.drawable.ic_folder_plus,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { pickFolder(); }
                });
        LinearLayout.LayoutParams fbp = Ui.wrap();
        fbp.leftMargin = Ui.dp(this, 8);
        pickRow.addView(folderBtn, fbp);
        filesArea.addView(pickRow);
        TextView fromDownloads = Ui.link(this,
                i18n.t("From downloads…"), R.drawable.ic_download,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        pickFromDownloads();
                    }
                });
        filesArea.addView(fromDownloads);
        stagedBox = new LinearLayout(this);
        stagedBox.setOrientation(LinearLayout.VERTICAL);
        filesArea.addView(stagedBox);
        compose.addView(filesArea);

        textArea = new LinearLayout(this);
        textArea.setOrientation(LinearLayout.VERTICAL);
        textArea.setVisibility(View.GONE);
        textInput = Ui.input(this, i18n.t("Type or paste text…"));
        textInput.setMinLines(4);
        textInput.setGravity(Gravity.TOP);
        LinearLayout.LayoutParams tip = Ui.matchWrap();
        tip.topMargin = Ui.dp(this, 10);
        textInput.setLayoutParams(tip);
        textInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a,
                    int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a,
                    int b, int c) {}
            @Override public void afterTextChanged(Editable e) {
                charCount.setText(i18n.t("{count} characters", "count",
                        e.length()));
                updateSendButton();
            }
        });
        textArea.addView(textInput);
        LinearLayout textRow = new LinearLayout(this);
        textRow.setOrientation(LinearLayout.HORIZONTAL);
        textRow.setGravity(Gravity.CENTER_VERTICAL);
        textRow.addView(Ui.button(this, i18n.t("Paste"), R.drawable.ic_clipboard_paste,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        ClipboardManager cm = (ClipboardManager)
                                getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null && cm.hasPrimaryClip()
                                && cm.getPrimaryClip().getItemCount() > 0) {
                            CharSequence text = cm.getPrimaryClip()
                                    .getItemAt(0).coerceToText(
                                            SendActivity.this);
                            if (text != null) textInput.setText(text);
                        }
                    }
                }));
        charCount = Ui.small(this, i18n.t("{count} characters",
                "count", 0));
        LinearLayout.LayoutParams ccp = Ui.wrap();
        ccp.leftMargin = Ui.dp(this, 10);
        textRow.addView(charCount, ccp);
        textArea.addView(textRow);
        compose.addView(textArea);
        content.addView(compose);

        sendButton = Ui.primaryButton(this, i18n.t("Pick a device"), R.drawable.ic_send,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { doSend(); }
                });
        LinearLayout.LayoutParams sbp = Ui.matchWrap();
        sbp.topMargin = Ui.dp(this, 14);
        sendButton.setLayoutParams(sbp);
        content.addView(sendButton);

        transfersBox = section(content, i18n.t("Transfers"));
        messagesBox = section(content, i18n.t("Received text"));
        historyBox = section(content, i18n.t("Recent"));
        settingsBox = section(content, i18n.t("Prism Send settings"));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        root.addView(scroll, Ui.weightTall());
        if (i18n.isRtl()) root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        Ui.applyInsets(root);
        setContentView(root);
    }

    private LinearLayout section(LinearLayout parent, String title) {
        parent.addView(Ui.section(this, title));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        parent.addView(box);
        return box;
    }

    // ------------------------------------------------------------- renders
    private void renderAll() {
        renderHeader();
        renderDevices();
        renderMode();
        renderStaged();
        renderTransfers();
        renderMessages();
        renderHistory();
        renderSettings();
        updateSendButton();
    }

    private void renderSoon() {
        if (renderPending) return;
        renderPending = true;
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                renderPending = false;
                if (!isFinishing() && !isDestroyed()) renderAll();
            }
        }, 300);
    }

    private void renderHeader() {
        headerBox.removeAllViews();
        SendEngine.Status st = engine.status();
        LinearLayout card = Ui.card(this);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(beamDot(st.alias));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tp = Ui.weight();
        tp.leftMargin = Ui.dp(this, 10);
        texts.setLayoutParams(tp);
        texts.addView(Ui.label(this, st.alias));
        String state;
        if (st.problem != null) state = problemText(st.problem, st.detail);
        else if (!st.running) state = i18n.t("Starting…");
        else if (st.interfaces.isEmpty())
            state = i18n.t("No network — connect to Wi-Fi to send and receive");
        else state = i18n.t("Ready to receive · {network}", "network",
                st.interfaces.get(0));
        TextView stateView = Ui.small(this, state);
        boolean offline = st.problem != null || st.interfaces.isEmpty();
        if (offline) stateView.setTextColor(Theme.danger(this));
        Ui.setLeadingIcon(stateView,
                offline ? R.drawable.ic_wifi_off : R.drawable.ic_wifi,
                offline ? Theme.danger(this) : Theme.accent(this), 16);
        texts.addView(stateView);
        if (st.otherPort)
            texts.addView(Ui.small(this, i18n.t(
                    "Port {port} was busy, so Prism Send is using {actual}.",
                    "port", settings.sendPort(), "actual", st.port)));
        texts.addView(Ui.small(this, (st.https ? "HTTPS" : "HTTP")
                + " · " + i18n.t("Port {port}", "port", st.port)
                + " · LocalSend " + LocalSend.PROTOCOL_VERSION));
        row.addView(texts);
        card.addView(row);
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams ap = Ui.matchWrap();
        ap.topMargin = Ui.dp(this, 10);
        actions.setLayoutParams(ap);
        actions.addView(Ui.button(this, i18n.t("Rename…"), R.drawable.ic_pencil,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { renameDialog(); }
                }));
        TextView again = Ui.button(this, i18n.t("Look again"), R.drawable.ic_refresh_cw,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        engine.refresh();
                        Toast.makeText(SendActivity.this,
                                i18n.t("Looking for devices…"),
                                Toast.LENGTH_SHORT).show();
                    }
                });
        LinearLayout.LayoutParams agp = Ui.wrap();
        agp.leftMargin = Ui.dp(this, 8);
        actions.addView(again, agp);
        card.addView(actions);
        headerBox.addView(card);
    }

    private View beamDot(String alias) {
        View dot = new View(this);
        int size = Ui.dp(this, 36);
        dot.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        try {
            d.setColor(Color.parseColor(LocalSend.beamColor(alias)));
        } catch (Exception e) {
            d.setColor(Theme.accent(this));
        }
        dot.setBackground(d);
        dot.setContentDescription(alias);
        return dot;
    }

    private void renderDevices() {
        devicesBox.removeAllViews();
        List<SendEngine.Device> devices = engine.devices();
        // One device nearby is picked for you (upstream).
        if (devices.size() == 1 && selectedDevices.isEmpty())
            selectedDevices.add(devices.get(0).id);
        selectedDevices.retainAll(deviceIds(devices));
        if (devices.isEmpty()) {
            SendEngine.Status st = engine.status();
            devicesBox.addView(Ui.empty(this, st.interfaces.isEmpty()
                    ? i18n.t("No network — connect to Wi-Fi to send and receive")
                    : i18n.t("No devices yet. Open Prism Send or LocalSend "
                            + "on the other device, on the same Wi-Fi.")));
        }
        for (final SendEngine.Device dev : devices) {
            LinearLayout card = Ui.card(this);
            LinearLayout.LayoutParams lp = Ui.matchWrap();
            lp.bottomMargin = Ui.dp(this, 8);
            card.setLayoutParams(lp);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            CheckBox box = Ui.checkBox(this);
            box.setChecked(selectedDevices.contains(dev.id));
            box.setContentDescription(dev.alias);
            box.setOnCheckedChangeListener(
                    new CompoundButton.OnCheckedChangeListener() {
                        @Override public void onCheckedChanged(
                                CompoundButton b, boolean checked) {
                            if (checked) selectedDevices.add(dev.id);
                            else selectedDevices.remove(dev.id);
                            updateSendButton();
                        }
                    });
            row.addView(box);
            row.addView(beamDot(dev.alias));
            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams tp = Ui.weight();
            tp.leftMargin = Ui.dp(this, 10);
            texts.setLayoutParams(tp);
            LinearLayout nameRow = new LinearLayout(this);
            nameRow.setOrientation(LinearLayout.HORIZONTAL);
            nameRow.setGravity(Gravity.CENTER_VERTICAL);
            nameRow.addView(Ui.label(this, dev.alias));
            if (dev.prism)
                nameRow.addView(Ui.badge(this, "Prism", Theme.accent(this), R.drawable.ic_gem));
            if (dev.favourite)
                nameRow.addView(Ui.iconBadge(this, R.drawable.ic_star,
                        Theme.accent(this), i18n.t("Favourite")));
            texts.addView(nameRow);
            texts.addView(Ui.small(this,
                    (dev.model == null || dev.model.isEmpty()
                            ? i18n.t("LocalSend device") : dev.model)
                    + " · " + dev.ip + ":" + dev.port
                    + " · " + (dev.https ? "HTTPS" : "HTTP")
                    + (dev.verified ? " · " + i18n.t("Verified") : "")));
            row.addView(texts);
            card.addView(row);
            LinearLayout actions = new LinearLayout(this);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams ap = Ui.matchWrap();
            ap.topMargin = Ui.dp(this, 6);
            actions.setLayoutParams(ap);
            if (dev.verified && dev.fingerprint != null) {
                actions.addView(Ui.link(this, dev.favourite
                        ? i18n.t("Accept without asking: on")
                        : i18n.t("Accept without asking"),
                        dev.favourite ? R.drawable.ic_shield_check
                                : R.drawable.ic_shield,
                        new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                engine.setFavourite(dev.fingerprint,
                                        dev.alias, !dev.favourite);
                                renderSoon();
                            }
                        }));
            }
            if (dev.manual) {
                TextView remove = Ui.link(this, i18n.t("Remove"), R.drawable.ic_trash_2,
                        new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                engine.removeDevice(dev.id);
                                renderSoon();
                            }
                        });
                LinearLayout.LayoutParams rp = Ui.wrap();
                rp.leftMargin = Ui.dp(this, 12);
                actions.addView(remove, rp);
            }
            if (actions.getChildCount() > 0) card.addView(actions);
            devicesBox.addView(card);
        }
        devicesBox.addView(Ui.link(this, i18n.t("Add by address…"), R.drawable.ic_wifi,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        addByAddressDialog();
                    }
                }));
    }

    private Set<String> deviceIds(List<SendEngine.Device> devices) {
        Set<String> ids = new HashSet<>();
        for (SendEngine.Device d : devices) ids.add(d.id);
        return ids;
    }

    private void renderMode() {
        modeBox.removeAllViews();
        String[][] modes = {{"files", "Files"}, {"text", "Text"}};
        int[] modeIcons = {R.drawable.ic_folder, R.drawable.ic_message_square};
        for (int mi = 0; mi < modes.length; mi++) {
            final String[] m = modes[mi];
            TextView chip = Ui.chip(this, i18n.t(m[1]), mode.equals(m[0]),
                    modeIcons[mi]);
            LinearLayout.LayoutParams lp = Ui.wrap();
            lp.rightMargin = Ui.dp(this, 6);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    mode = m[0];
                    renderMode();
                    updateSendButton();
                }
            });
            modeBox.addView(chip, lp);
        }
        filesArea.setVisibility("files".equals(mode)
                ? View.VISIBLE : View.GONE);
        textArea.setVisibility("text".equals(mode)
                ? View.VISIBLE : View.GONE);
    }

    private void renderStaged() {
        stagedBox.removeAllViews();
        if (staged.isEmpty()) {
            stagedBox.addView(Ui.small(this,
                    i18n.t("Nothing chosen yet.")));
            return;
        }
        long total = 0;
        boolean unknown = false;
        for (final Staged s : staged) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
            TextView stagedName = Ui.body(this, s.label);
            Ui.setLeadingIcon(stagedName,
                    s.item != null && s.item.tree ? R.drawable.ic_folder
                            : Ui.fileIconRes(s.label),
                    Theme.accent(this), 18);
            row.addView(stagedName, Ui.weight());
            row.addView(Ui.small(this, s.size < 0
                    ? (s.item.tree ? i18n.t("Folder") : "—")
                    : Format.bytes(s.size)));
            Button remove = Ui.iconButton(this, Theme.from(this),
                    R.drawable.ic_x, i18n.t("Remove"));
            remove.setLayoutParams(new LinearLayout.LayoutParams(
                    Ui.dp(this, 48), Ui.dp(this, 48)));
            remove.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            staged.remove(s);
                            renderStaged();
                            updateSendButton();
                        }
                    });
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 48), Ui.dp(this, 48));
            rp.leftMargin = Ui.dp(this, 8);
            row.addView(remove, rp);
            stagedBox.addView(row);
            if (s.size < 0) unknown = true; else total += s.size;
        }
        stagedBox.addView(Ui.small(this, i18n.t("{count} items · {size}",
                "count", staged.size(), "size",
                Format.bytes(total) + (unknown ? "+" : ""))));
    }

    private void renderTransfers() {
        transfersBox.removeAllViews();
        List<SendEngine.Transfer> transfers = engine.transfers();
        if (transfers.isEmpty()) {
            transfersBox.addView(Ui.empty(this,
                    i18n.t("No transfers yet.")));
            return;
        }
        for (final SendEngine.Transfer t : transfers) {
            LinearLayout card = Ui.card(this);
            LinearLayout.LayoutParams lp = Ui.matchWrap();
            lp.bottomMargin = Ui.dp(this, 8);
            card.setLayoutParams(lp);
            TextView transferTitle = Ui.label(this, t.device.alias);
            Ui.setLeadingIcon(transferTitle,
                    "in".equals(t.direction)
                            ? R.drawable.ic_arrow_down_to_line
                            : R.drawable.ic_arrow_up_from_line,
                    Theme.accent(this), 18);
            card.addView(transferTitle);
            card.addView(Ui.small(this, transferLine(t)));
            if (t.total > 0 && (t.state.isActive()
                    || t.state == LocalSend.State.DONE
                    || t.state == LocalSend.State.PARTIAL)) {
                ProgressBar bar = new ProgressBar(this, null,
                        android.R.attr.progressBarStyleHorizontal);
                bar.setMax(100);
                bar.setProgress(t.total <= 0 ? 0
                        : (int) Math.min(100, t.done * 100 / t.total));
                LinearLayout.LayoutParams bp = Ui.matchWrap();
                bp.topMargin = Ui.dp(this, 6);
                bar.setLayoutParams(bp);
                card.addView(bar);
            }
            if (t.text == null) {
                for (SendEngine.FileProgress fp : t.files) {
                    LinearLayout row = new LinearLayout(this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setPadding(0, Ui.dp(this, 2), 0, 0);
                    row.addView(Ui.small(this, fp.name), Ui.weight());
                    String right = fileStateText(fp);
                    if ("moving".equals(fp.state) && fp.size > 0)
                        right += " " + (fp.done * 100 / fp.size) + "%";
                    row.addView(Ui.small(this, right));
                    card.addView(row);
                }
                if (t.fileCount > t.files.size())
                    card.addView(Ui.small(this, i18n.t(
                            "…and {count} more files", "count",
                            t.fileCount - t.files.size())));
            }
            if (t.state.isActive()) {
                card.addView(Ui.link(this, i18n.t("Cancel"), R.drawable.ic_x,
                        new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                engine.cancelTransfer(t.id);
                                renderSoon();
                            }
                        }));
            }
            transfersBox.addView(card);
        }
    }

    private String transferLine(SendEngine.Transfer t) {
        String device = t.device.alias;
        switch (t.state) {
            case PREPARING: return i18n.t("Preparing…");
            case WAITING:
                return i18n.t("Waiting for {device} to accept…",
                        "device", device);
            case NEED_PIN:
                return i18n.t("{device} asks for a PIN", "device", device);
            case SENDING: {
                String verb = "in".equals(t.direction)
                        ? i18n.t("Receiving… {percent}%", "percent",
                                percent(t))
                        : i18n.t("Sending… {percent}%", "percent",
                                percent(t));
                return verb + " · " + Format.bytes(t.done) + " / "
                        + Format.bytes(t.total) + " · "
                        + Format.speed(t.speed);
            }
            case DONE:
                return t.text != null ? i18n.t("Text sent")
                        : "in".equals(t.direction)
                                ? i18n.t("Received · {size}", "size",
                                        Format.bytes(t.total))
                                : i18n.t("Sent · {size}", "size",
                                        Format.bytes(t.total));
            case PARTIAL:
                return i18n.t("Some files did not get through");
            case DECLINED:
                return i18n.t("{device} declined", "device", device);
            case BUSY:
                return i18n.t("{device} is busy with another transfer",
                        "device", device);
            case CANCELLED: return i18n.t("Cancelled");
            default:
                return problemText(t.error, null);
        }
    }

    private int percent(SendEngine.Transfer t) {
        return t.total <= 0 ? 0
                : (int) Math.min(100, t.done * 100 / t.total);
    }

    private String fileStateText(SendEngine.FileProgress fp) {
        switch (fp.state) {
            case "moving": return i18n.t("Sending…");
            case "done": return i18n.t("Done");
            case "skipped": return i18n.t("Skipped");
            case "failed": return i18n.t("Failed");
            default: return i18n.t("Waiting");
        }
    }

    private void renderMessages() {
        messagesBox.removeAllViews();
        if (messages.isEmpty()) {
            messagesBox.addView(Ui.empty(this,
                    i18n.t("No text received yet.")));
            return;
        }
        for (final SendEngine.TextMessage msg : messages) {
            LinearLayout card = Ui.card(this);
            LinearLayout.LayoutParams lp = Ui.matchWrap();
            lp.bottomMargin = Ui.dp(this, 8);
            card.setLayoutParams(lp);
            card.addView(Ui.label(this, i18n.t("Text from {device}",
                    "device", msg.device.alias)));
            TextView text = Ui.body(this, msg.text);
            text.setTextIsSelectable(true);
            card.addView(text);
            LinearLayout actions = new LinearLayout(this);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.addView(Ui.link(this, i18n.t("Copy"), R.drawable.ic_copy,
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            copyText(msg.text);
                        }
                    }));
            TextView share = Ui.link(this, i18n.t("Share"), R.drawable.ic_share_2,
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            Intent send = new Intent(Intent.ACTION_SEND);
                            send.setType("text/plain");
                            send.putExtra(Intent.EXTRA_TEXT, msg.text);
                            startActivity(Intent.createChooser(send,
                                    i18n.t("Share")));
                        }
                    });
            LinearLayout.LayoutParams shp = Ui.wrap();
            shp.leftMargin = Ui.dp(this, 12);
            actions.addView(share, shp);
            final String url = LocalSend.firstUrl(msg.text);
            if (url != null) {
                TextView open = Ui.link(this, i18n.t("Open link"),
                        R.drawable.ic_external_link,
                        new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                try {
                                    startActivity(new Intent(
                                            Intent.ACTION_VIEW,
                                            Uri.parse(url)));
                                } catch (Exception ignored) {}
                            }
                        });
                LinearLayout.LayoutParams op = Ui.wrap();
                op.leftMargin = Ui.dp(this, 12);
                actions.addView(open, op);
                TextView download = Ui.link(this,
                        i18n.t("Download with Prism"), R.drawable.ic_download,
                        new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                Intent main = new Intent(SendActivity.this,
                                        MainActivity.class);
                                main.putExtra("url", url);
                                main.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
                                startActivity(main);
                            }
                        });
                LinearLayout.LayoutParams dp2 = Ui.wrap();
                dp2.leftMargin = Ui.dp(this, 12);
                actions.addView(download, dp2);
            }
            card.addView(actions);
            messagesBox.addView(card);
        }
    }

    private void renderHistory() {
        historyBox.removeAllViews();
        List<SendEngine.HistoryEntry> history = engine.history();
        if (history.isEmpty()) {
            historyBox.addView(Ui.empty(this, i18n.t("Nothing yet.")));
            return;
        }
        int shown = 0;
        for (SendEngine.HistoryEntry e : history) {
            if (++shown > 20) break;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
            String what = e.text != null
                    ? i18n.t("Text") + ": " + truncate(e.text, 80)
                    : e.names.isEmpty()
                            ? i18n.t("{count} files", "count", e.fileCount)
                            : joinNames(e);
            TextView historyTitle = Ui.body(this, e.device + " · " + what);
            Ui.setLeadingIcon(historyTitle,
                    "in".equals(e.direction)
                            ? R.drawable.ic_arrow_down_to_line
                            : R.drawable.ic_arrow_up_from_line,
                    Theme.accent(this), 18);
            row.addView(historyTitle);
            row.addView(Ui.small(this, Format.date(e.at, "fa".equals(i18n.code()),
                    i18n.t("Today"), i18n.t("Yesterday")) + " · "
                    + Format.bytes(e.total)
                    + (e.ok ? "" : " · " + i18n.t("Failed"))));
            historyBox.addView(row);
        }
        historyBox.addView(Ui.link(this, i18n.t("Clear history"), R.drawable.ic_eraser,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        engine.clearHistory();
                        renderSoon();
                    }
                }));
    }

    private String joinNames(SendEngine.HistoryEntry e) {
        StringBuilder b = new StringBuilder();
        for (String n : e.names) {
            if (b.length() > 0) b.append(", ");
            b.append(n);
        }
        if (e.fileCount > e.names.size())
            b.append(i18n.t(" …and {count} more files", "count",
                    e.fileCount - e.names.size()));
        return b.toString();
    }

    private static String truncate(String s, int max) {
        String one = s.replace('\n', ' ');
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }

    private void renderSettings() {
        settingsBox.removeAllViews();
        LinearLayout card = Ui.card(this);
        // Receive folder.
        String folderUri = settings.sendFolderUri();
        card.addView(Ui.label(this, i18n.t("Received files go to")));
        card.addView(Ui.small(this, folderUri == null
                || folderUri.isEmpty()
                ? "Download/Prism/Prism Send"
                : settings.sendFolderName()));
        LinearLayout folderRow = new LinearLayout(this);
        folderRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams frp = Ui.matchWrap();
        frp.topMargin = Ui.dp(this, 6);
        folderRow.setLayoutParams(frp);
        folderRow.addView(Ui.button(this, i18n.t("Browse…"), R.drawable.ic_folder_open,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        pickReceiveFolder();
                    }
                }));
        if (folderUri != null && !folderUri.isEmpty()) {
            TextView reset = Ui.button(this, i18n.t("Use default folder"),
                    R.drawable.ic_rotate_ccw,
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            settings.setSendFolder(null, null);
                            renderSoon();
                        }
                    });
            LinearLayout.LayoutParams rp = Ui.wrap();
            rp.leftMargin = Ui.dp(this, 8);
            folderRow.addView(reset, rp);
        }
        card.addView(folderRow);

        card.addView(switchRow(i18n.t(
                "Show received files in the download list"),
                settings.sendAddToList(),
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(
                            CompoundButton b, boolean checked) {
                        settings.setSendAddToList(checked);
                    }
                }));
        card.addView(switchRow(i18n.t(
                "Several connections between Prisms (faster)"),
                settings.sendFast(),
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(
                            CompoundButton b, boolean checked) {
                        settings.setSendFast(checked);
                        engine.applySettings();
                    }
                }));
        card.addView(switchRow(i18n.t("Encrypt transfers (HTTPS)"),
                settings.sendHttps(),
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(
                            CompoundButton b, boolean checked) {
                        settings.setSendHttps(checked);
                        engine.applySettings();
                        renderSoon();
                    }
                }));
        card.addView(Ui.small(this, i18n.t(
                "Off speaks plain HTTP, like LocalSend with encryption "
                + "off. Changing this restarts Prism Send.")));

        // PIN.
        LinearLayout pinRow = new LinearLayout(this);
        pinRow.setOrientation(LinearLayout.HORIZONTAL);
        pinRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams pnp = Ui.matchWrap();
        pnp.topMargin = Ui.dp(this, 12);
        pinRow.setLayoutParams(pnp);
        LinearLayout pinTexts = new LinearLayout(this);
        pinTexts.setOrientation(LinearLayout.VERTICAL);
        pinTexts.addView(Ui.label(this,
                i18n.t("Ask senders for a PIN")));
        pinTexts.addView(Ui.small(this, engine.status().pinSet
                ? i18n.t("A PIN is set")
                : i18n.t("No PIN — anyone nearby can ask to send")));
        pinRow.addView(pinTexts, Ui.weight());
        pinRow.addView(Ui.button(this, i18n.t("Set PIN…"), R.drawable.ic_key_round,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { pinDialog(); }
                }));
        card.addView(pinRow);

        // Port.
        LinearLayout portRow = new LinearLayout(this);
        portRow.setOrientation(LinearLayout.HORIZONTAL);
        portRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams pop = Ui.matchWrap();
        pop.topMargin = Ui.dp(this, 12);
        portRow.setLayoutParams(pop);
        LinearLayout portTexts = new LinearLayout(this);
        portTexts.setOrientation(LinearLayout.VERTICAL);
        portTexts.addView(Ui.label(this, i18n.t("Port")));
        portTexts.addView(Ui.small(this, i18n.t(
                "LocalSend uses 53317. Changing this restarts Prism Send.")));
        portRow.addView(portTexts, Ui.weight());
        final EditText portInput = Ui.input(this, "53317");
        portInput.setText(String.valueOf(settings.sendPort()));
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        portInput.setSingleLine(true);
        portInput.setMinWidth(Ui.dp(this, 96));
        portRow.addView(portInput);
        TextView apply = Ui.button(this, i18n.t("Apply"), R.drawable.ic_check,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        try {
                            int port = Integer.parseInt(
                                    portInput.getText().toString().trim());
                            if (port < 1024 || port > 65535)
                                throw new NumberFormatException();
                            settings.setSendPort(port);
                            engine.applySettings();
                            renderSoon();
                        } catch (NumberFormatException e) {
                            Toast.makeText(SendActivity.this, i18n.t(
                                    "Port must be between 1024 and 65535"),
                                    Toast.LENGTH_SHORT).show();
                        }
                    }
                });
        LinearLayout.LayoutParams alp = Ui.wrap();
        alp.leftMargin = Ui.dp(this, 8);
        portRow.addView(apply, alp);
        card.addView(portRow);

        // Fingerprint.
        String fp = engine.fingerprint();
        if (fp != null && !fp.isEmpty()) {
            LinearLayout fpRow = new LinearLayout(this);
            fpRow.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams fpp = Ui.matchWrap();
            fpp.topMargin = Ui.dp(this, 12);
            fpRow.setLayoutParams(fpp);
            fpRow.addView(Ui.label(this, i18n.t("Fingerprint")));
            TextView fpView = Ui.small(this, fp);
            fpView.setTextIsSelectable(true);
            fpRow.addView(fpView);
            card.addView(fpRow);
        }

        // Favourites.
        List<Map<String, Object>> favs = engine.favouriteList();
        if (!favs.isEmpty()) {
            TextView favTitle = Ui.label(this, i18n.t(
                    "Accept files without asking"));
            LinearLayout.LayoutParams ftp = Ui.matchWrap();
            ftp.topMargin = Ui.dp(this, 12);
            favTitle.setLayoutParams(ftp);
            card.addView(favTitle);
            for (final Map<String, Object> fav : favs) {
                final String fp2 = String.valueOf(fav.get("fingerprint"));
                final String alias = String.valueOf(fav.get("alias"));
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                TextView favName = Ui.body(this, alias);
                Ui.setLeadingIcon(favName, R.drawable.ic_star,
                        Theme.accent(this), 18);
                row.addView(favName, Ui.weight());
                row.addView(Ui.link(this, i18n.t("Remove"), R.drawable.ic_trash_2,
                        new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                engine.setFavourite(fp2, alias, false);
                                renderSoon();
                            }
                        }));
                card.addView(row);
            }
        }
        settingsBox.addView(card);
    }

    private LinearLayout switchRow(String label, boolean checked,
            CompoundButton.OnCheckedChangeListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.topMargin = Ui.dp(this, 10);
        row.setLayoutParams(lp);
        row.addView(Ui.body(this, label), Ui.weight());
        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setContentDescription(label);
        sw.setOnCheckedChangeListener(listener);
        row.addView(sw);
        return row;
    }

    private void updateSendButton() {
        int count = selectedDevices.size();
        boolean hasPayload = "text".equals(mode)
                ? textInput != null
                        && !textInput.getText().toString().trim().isEmpty()
                : !staged.isEmpty();
        String label;
        if (count == 0) label = i18n.t("Pick a device");
        else if (count == 1) {
            String alias = "";
            for (SendEngine.Device d : engine.devices())
                if (selectedDevices.contains(d.id)) alias = d.alias;
            label = i18n.t("Send to {device}", "device", alias);
        } else label = i18n.t("Send to {count} devices", "count", count);
        sendButton.setText(label);
        boolean enabled = count > 0 && hasPayload;
        sendButton.setEnabled(enabled);
        sendButton.setAlpha(enabled ? 1f : 0.45f);
    }

    // -------------------------------------------------------------- actions
    private void doSend() {
        List<SendEngine.OutItem> items = new ArrayList<>();
        if ("text".equals(mode)) {
            String text = textInput.getText().toString();
            if (text.trim().isEmpty()) return;
            items.add(SendEngine.OutItem.text(text));
        } else {
            if (staged.isEmpty()) return;
            for (Staged s : staged) items.add(s.item);
        }
        try {
            engine.send(new ArrayList<>(selectedDevices), items);
        } catch (Exception e) {
            Toast.makeText(this, problemText(e.getMessage(), null),
                    Toast.LENGTH_LONG).show();
            return;
        }
        SendForegroundService.start(this);
        if ("text".equals(mode)) textInput.setText("");
        else staged.clear();
        renderSoon();
    }

    private void pickFiles() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQ_FILES);
        } catch (Exception e) {
            Toast.makeText(this, i18n.t("No file picker available"),
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void pickFolder() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQ_FOLDER_SEND);
        } catch (Exception e) {
            Toast.makeText(this, i18n.t("No file picker available"),
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void pickReceiveFolder() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQ_RECEIVE_FOLDER);
        } catch (Exception e) {
            Toast.makeText(this, i18n.t("No file picker available"),
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void pickFromDownloads() {
        final List<Models.DownloadItem> done = new ArrayList<>();
        for (Models.DownloadItem d : Db.get(this).downloads())
            if ("completed".equals(d.status) && d.targetUri != null
                    && !d.targetUri.isEmpty())
                done.add(d);
        if (done.isEmpty()) {
            Toast.makeText(this, i18n.t("No finished downloads yet."),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        String[] names = new String[done.size()];
        for (int i = 0; i < done.size(); i++)
            names[i] = done.get(i).fileName + " · "
                    + Format.bytes(done.get(i).totalSize);
        new AlertDialog.Builder(this)
                .setTitle(i18n.t("From downloads…"))
                .setItems(names, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog,
                            int which) {
                        Models.DownloadItem d = done.get(which);
                        Staged s = new Staged();
                        s.item = SendEngine.OutItem.file(
                                Uri.parse(d.targetUri));
                        s.label = d.fileName;
                        s.size = d.totalSize;
                        staged.add(s);
                        renderStaged();
                        updateSendButton();
                    }
                })
                .setNegativeButton(i18n.t("Cancel"), null)
                .show();
    }

    @Override protected void onActivityResult(int requestCode, int resultCode,
            Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        if (requestCode == REQ_FILES) {
            List<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null)
                for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                    Uri u = data.getClipData().getItemAt(i).getUri();
                    if (u != null) uris.add(u);
                }
            else if (data.getData() != null) uris.add(data.getData());
            for (Uri uri : uris) {
                takeRead(uri);
                Staged s = new Staged();
                s.item = SendEngine.OutItem.file(uri);
                s.label = displayName(uri);
                s.size = displaySize(uri);
                staged.add(s);
            }
            renderStaged();
            updateSendButton();
        } else if (requestCode == REQ_FOLDER_SEND && data.getData() != null) {
            Uri uri = data.getData();
            takeRead(uri);
            Staged s = new Staged();
            s.item = SendEngine.OutItem.folder(uri);
            s.label = Storage.safDisplayName(this, uri);
            if (s.label.isEmpty()) s.label = i18n.t("Folder");
            staged.add(s);
            renderStaged();
            updateSendButton();
        } else if (requestCode == REQ_RECEIVE_FOLDER
                && data.getData() != null) {
            Uri uri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {}
            settings.setSendFolder(uri.toString(),
                    Storage.safDisplayName(this, uri));
            renderSoon();
        }
    }

    private void takeRead(Uri uri) {
        try {
            getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {}
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null,
                null)) {
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null && !name.isEmpty()) return name;
            }
        } catch (Exception ignored) {}
        String last = uri.getLastPathSegment();
        return last == null ? i18n.t("File") : last;
    }

    private long displaySize(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0))
                return c.getLong(0);
        } catch (Exception ignored) {}
        return -1;
    }

    private void copyText(String text) {
        ClipboardManager cm = (ClipboardManager)
                getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Prism Send", text));
            Toast.makeText(this, i18n.t("Copied"), Toast.LENGTH_SHORT)
                    .show();
        }
    }

    // -------------------------------------------------------------- dialogs
    private void renameDialog() {
        LinearLayout box = Ui.column(this, 16);
        final EditText input = Ui.input(this, i18n.t("Device name"));
        input.setText(engine.alias());
        input.setSingleLine(true);
        box.addView(input);
        box.addView(Ui.small(this, i18n.t("Ready-made names")));
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.VERTICAL);
        for (final String[] preset : LocalSend.PRESETS) {
            TextView chip = Ui.link(this, preset[0],
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            input.setText(preset[0]);
                        }
                    });
            chips.addView(chip);
        }
        ScrollView scroll = new ScrollView(this);
        scroll.addView(chips);
        box.addView(scroll);
        new AlertDialog.Builder(this)
                .setTitle(i18n.t("Device name"))
                .setView(box)
                .setPositiveButton(i18n.t("Save"),
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(
                                    DialogInterface dialog, int which) {
                                String alias = LocalSend.cleanAlias(
                                        input.getText().toString());
                                if (alias.isEmpty()) return;
                                settings.setSendAlias(alias);
                                engine.applySettings();
                                renderSoon();
                            }
                        })
                .setNegativeButton(i18n.t("Cancel"), null)
                .show();
    }

    private void addByAddressDialog() {
        final EditText input = Ui.input(this, "192.168.1.20");
        input.setSingleLine(true);
        LinearLayout box = Ui.column(this, 16);
        box.addView(Ui.small(this, i18n.t(
                "The other device's address on this Wi-Fi, "
                + "for example 192.168.1.20 or 192.168.1.20:53317.")));
        box.addView(input);
        new AlertDialog.Builder(this)
                .setTitle(i18n.t("Add by address"))
                .setView(box)
                .setPositiveButton(i18n.t("Add"),
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(
                                    DialogInterface dialog, int which) {
                                final String address = input.getText()
                                        .toString().trim();
                                new Thread(new Runnable() {
                                    @Override public void run() {
                                        final String problem =
                                                engine.addDevice(address);
                                        handler.post(new Runnable() {
                                            @Override public void run() {
                                                if (isFinishing() || isDestroyed()) return;
                                                if (problem != null)
                                                    Toast.makeText(
                                                            SendActivity.this,
                                                            problemText(problem,
                                                                    null),
                                                            Toast.LENGTH_LONG)
                                                            .show();
                                                renderSoon();
                                            }
                                        });
                                    }
                                }).start();
                            }
                        })
                .setNegativeButton(i18n.t("Cancel"), null)
                .show();
    }

    private void pinDialog() {
        LinearLayout box = Ui.column(this, 16);
        final EditText input = Ui.input(this, "PIN");
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setSingleLine(true);
        box.addView(Ui.small(this, i18n.t(
                "Senders must type this PIN before you see their request. "
                + "Leave empty for no PIN.")));
        box.addView(input);
        new AlertDialog.Builder(this)
                .setTitle(i18n.t("Ask senders for a PIN"))
                .setView(box)
                .setPositiveButton(i18n.t("Save"),
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(
                                    DialogInterface dialog, int which) {
                                String pin = LocalSend.cleanPin(
                                        input.getText().toString());
                                settings.put("send.pinEnc", pin == null || pin.isEmpty()
                                        ? "" : SecretBox.encrypt(pin));
                                engine.applySettings();
                                renderSoon();
                            }
                        })
                .setNegativeButton(i18n.t("Cancel"), null)
                .show();
    }

    private void showRequest(final SendEngine.IncomingRequest request) {
        if (requestDialog != null && requestDialog.isShowing()) {
            if (request.id.equals(shownRequestId)) return;
            requestDialog.dismiss();
        }
        shownRequestId = request.id;
        LinearLayout box = Ui.column(this, 16);
        box.addView(Ui.label(this, i18n.t(
                "{device} wants to send you files", "device",
                request.device.alias)));
        box.addView(Ui.small(this, request.ip
                + (request.verified ? " · " + i18n.t("Verified") : "")
                + " · " + Format.bytes(request.total)
                + " · " + i18n.t("{count} files", "count",
                        request.fileCount)));
        box.addView(Ui.small(this, i18n.t("Save to {folder}", "folder",
                request.folderLabel)));
        if (request.freeSpace >= 0 && request.total > request.freeSpace)
            box.addView(Ui.small(this, i18n.t(
                    "Not enough free space for these files.")));
        final List<CheckBox> boxes = new ArrayList<>();
        LinearLayout files = new LinearLayout(this);
        files.setOrientation(LinearLayout.VERTICAL);
        for (SendEngine.FileProgress fp : request.files) {
            CheckBox box2 = Ui.checkBox(this);
            box2.setText(fp.name + " · " + Format.bytes(fp.size));
            box2.setChecked(true);
            box2.setTag(fp.id);
            boxes.add(box2);
            files.addView(box2);
        }
        if (request.fileCount > request.files.size())
            files.addView(Ui.small(this, i18n.t(
                    "…and {count} more files", "count",
                    request.fileCount - request.files.size())));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(files);
        box.addView(scroll);
        final CheckBox remember = Ui.checkBox(this);
        if (request.verified) {
            remember.setText(i18n.t(
                    "Always accept files from this device"));
            box.addView(remember);
        }
        requestDialog = new AlertDialog.Builder(this)
                .setTitle(i18n.t("Prism Send"))
                .setView(box)
                .setPositiveButton(i18n.t("Accept"),
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(
                                    DialogInterface dialog, int which) {
                                List<String> ids = new ArrayList<>();
                                for (CheckBox b : boxes)
                                    if (b.isChecked())
                                        ids.add((String) b.getTag());
                                engine.respond(request.id, true, ids,
                                        remember.isChecked());
                                shownRequestId = null;
                                renderSoon();
                            }
                        })
                .setNegativeButton(i18n.t("Decline"),
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(
                                    DialogInterface dialog, int which) {
                                engine.respond(request.id, false, null,
                                        false);
                                shownRequestId = null;
                                renderSoon();
                            }
                        })
                .setCancelable(false)
                .create();
        requestDialog.show();
    }

    private void showPinPrompt(final String transferId, String device,
                               boolean wrong) {
        pinTransferId = transferId;
        if (pinDialog != null && pinDialog.isShowing()) pinDialog.dismiss();
        LinearLayout box = Ui.column(this, 16);
        box.addView(Ui.small(this, wrong
                ? i18n.t("That PIN was not right. Try again.")
                : i18n.t("{device} asks for a PIN", "device", device)));
        final EditText input = Ui.input(this, "PIN");
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setSingleLine(true);
        box.addView(input);
        pinDialog = new AlertDialog.Builder(this)
                .setTitle(i18n.t("PIN required"))
                .setView(box)
                .setPositiveButton(i18n.t("Send"),
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(
                                    DialogInterface dialog, int which) {
                                engine.providePin(transferId,
                                        input.getText().toString().trim());
                            }
                        })
                .setNegativeButton(i18n.t("Cancel"),
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(
                                    DialogInterface dialog, int which) {
                                engine.cancelTransfer(transferId);
                            }
                        })
                .setCancelable(false)
                .create();
        pinDialog.show();
    }

    /** Upstream send problem wording (app/src/lib/send.ts). */
    private String problemText(String code, String detail) {
        if (code == null) return i18n.t("Something went wrong.");
        switch (code) {
            case "noNetwork":
                return i18n.t("No network — connect to Wi-Fi to send and receive");
            case "portBusy":
                return i18n.t("Prism Send could not start: its port is in use.");
            case "badAddress":
                return i18n.t("That does not look like an address. "
                        + "Try 192.168.1.20 or 192.168.1.20:53317.");
            case "itsMe":
                return i18n.t("That address is this device.");
            case "unreachable":
                return i18n.t("Could not reach that device. "
                        + "Check both are on the same Wi-Fi.");
            case "notRunning":
                return i18n.t("Prism Send is not running there. "
                        + "Open Prism Send or LocalSend on that device.");
            case "identityChanged":
                return i18n.t("That device's identity changed, so nothing "
                        + "was sent. If you reinstalled the app there, "
                        + "remove it from favourites and try again.");
            case "diskFull":
                return i18n.t("Not enough free space on this device.");
            case "someFailed":
                return i18n.t("Some files did not get through");
            case "cancelledByOther":
                return i18n.t("The other device cancelled");
            case "timeout":
                return i18n.t("The other device did not answer in time.");
            case "connectionLost":
                return i18n.t("The connection was lost.");
            case "noFingerprint":
                return i18n.t("That device could not be verified.");
            default:
                return detail == null || detail.isEmpty()
                        ? i18n.t("Something went wrong.")
                        : i18n.t("Something went wrong.") + " (" + detail + ")";
        }
    }

    // -------------------------------------------------------------- listener
    @Override public void onStatus() { renderSoon(); }
    @Override public void onDevices() { renderSoon(); }
    @Override public void onTransfer(SendEngine.Transfer t) {
        renderSoon();
    }
    @Override public void onHistory() { renderSoon(); }
    @Override public void onRequest(
            final SendEngine.IncomingRequest request) {
        handler.post(new Runnable() {
            @Override public void run() {
                if (isFinishing() || isDestroyed()) return;
                showRequest(request);
            }
        });
    }
    @Override public void onRequestClosed(final String id, final String reason) {
        handler.post(new Runnable() {
            @Override public void run() {
                if (isFinishing() || isDestroyed()) return;
                if (id != null && id.equals(shownRequestId)) {
                    if (requestDialog != null && requestDialog.isShowing())
                        requestDialog.dismiss();
                    shownRequestId = null;
                }
                if ("cancelled".equals(reason))
                    Toast.makeText(SendActivity.this,
                            i18n.t("The other device cancelled"),
                            Toast.LENGTH_SHORT).show();
                else if ("timeout".equals(reason))
                    Toast.makeText(SendActivity.this,
                            i18n.t("The request timed out"),
                            Toast.LENGTH_SHORT).show();
                renderSoon();
            }
        });
    }
    @Override public void onMessage(final SendEngine.TextMessage message) {
        handler.post(new Runnable() {
            @Override public void run() {
                if (isFinishing() || isDestroyed()) return;
                messages.add(0, message);
                while (messages.size() > 100) messages.remove(messages.size() - 1);
                renderSoon();
            }
        });
    }
    @Override public void onNeedPin(final String transferId,
            final String device, final boolean wrong) {
        handler.post(new Runnable() {
            @Override public void run() {
                if (isFinishing() || isDestroyed()) return;
                showPinPrompt(transferId, device, wrong);
            }
        });
    }
}
