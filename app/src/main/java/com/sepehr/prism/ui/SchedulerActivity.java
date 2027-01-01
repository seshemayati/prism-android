package com.sepehr.prism.ui;

import com.sepehr.prism.R;

import android.app.*;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import com.sepehr.prism.core.Schedule;
import com.sepehr.prism.data.Models.DownloadQueue;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.service.*;
import com.sepehr.prism.util.Format;
import java.util.*;

/**
 * Scheduler mirroring upstream SchedulerSheet: per-queue schedule with
 * enabled, start/stop time, weekdays, once date, retry failed, and the
 * post-queue action Android allows (none / notify / stop queue; desktop
 * power actions dropped). Next run shown; saving re-arms AlarmManager.
 */
public final class SchedulerActivity extends Activity {
    private Theme th;
    private I18n i18n;
    private Manager manager;
    private LinearLayout root;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        th = Theme.from(this);
        i18n = I18n.get(this);
        manager = Manager.get(this);
        build();
    }

    private void build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackground(th.ambientBackground());
        if (i18n.isRtl()) scroll.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root = Ui.column(this, 20);

        LinearLayout top = Ui.row(this);
        Button back = Ui.iconButton(this, th, R.drawable.ic_chevron_left, i18n.t("Back"));
        back.setContentDescription(i18n.t("Back"));
        back.setOnClickListener(v -> finish());
        top.addView(back);
        top.addView(Ui.screenTitle(this, th, i18n.t("Scheduler")), Ui.weight(1));
        root.addView(top, Ui.matchWrap());

        List<DownloadQueue> queues = manager.db().queues();
        if (queues.isEmpty())
            root.addView(Ui.text(this, th, i18n.t("No queues yet."),
                    Theme.TEXT_MD, th.textSecondary, false), Ui.matchWrap());
        for (DownloadQueue q : queues) root.addView(queueCard(q), Ui.matchWrap());

        scroll.addView(root);
        Ui.applyInsets(scroll);
        setContentView(scroll);
    }

    private View queueCard(DownloadQueue q) {
        Schedule sc = q.schedule;
        LinearLayout card = Ui.column(this, 14);
        card.setBackground(th.glass(Theme.R_LG, Ui.density(this)));
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.topMargin = Ui.dp(this, 12);
        card.setLayoutParams(lp);

        LinearLayout head = Ui.row(this);
        head.addView(Ui.text(this, th, q.name, Theme.TEXT_MD, th.textPrimary, true),
                Ui.weight(1));
        head.addView(Ui.text(this, th, i18n.t(q.running ? "Running" : "Stopped"),
                Theme.TEXT_SM, th.statusColor(q.running ? "downloading" : "paused"), false));
        card.addView(head, Ui.matchWrap());

        Switch enabled = new Switch(this);
        enabled.setText(i18n.t("Schedule enabled"));
        Ui.styleSwitch(th, enabled);
        enabled.setChecked(sc.enabled);
        card.addView(Ui.spacer(this, 8));
        card.addView(enabled, Ui.matchWrap());

        // Start / stop times
        final String[] startTime = {sc.startTime};
        final String[] stopTime = {sc.stopTime};
        LinearLayout times = Ui.row(this);
        Button startBtn = Ui.ghostButton(this, th,
                i18n.t("Start at") + " " + orDash(startTime[0]), R.drawable.ic_play);
        startBtn.setOnClickListener(v -> pickTime(startTime[0], t -> {
            startTime[0] = t;
            startBtn.setText(i18n.t("Start at") + " " + orDash(t));
        }));
        times.addView(startBtn, Ui.weight(1));
        times.addView(Ui.gap(this, 8));
        Button stopBtn = Ui.ghostButton(this, th,
                i18n.t("Stop at") + " " + orDash(stopTime[0]), R.drawable.ic_pause);
        stopBtn.setOnClickListener(v -> pickTime(stopTime[0], t -> {
            stopTime[0] = t;
            stopBtn.setText(i18n.t("Stop at") + " " + orDash(t));
        }));
        times.addView(stopBtn, Ui.weight(1));
        card.addView(Ui.spacer(this, 8));
        card.addView(times, Ui.matchWrap());
        card.addView(Ui.text(this, th, i18n.t("Unfinished files pause and continue next time"),
                Theme.TEXT_SM, th.textTertiary, false));

        // Weekdays Mon..Sun
        card.addView(label(i18n.t("On days")));
        LinearLayout daysRow = Ui.row(this);
        String[] dayNames = {i18n.t("Mon"), i18n.t("Tue"), i18n.t("Wed"),
                i18n.t("Thu"), i18n.t("Fri"), i18n.t("Sat"), i18n.t("Sun")};
        List<CheckBox> dayChecks = new ArrayList<>();
        for (int d = 1; d <= 7; d++) {
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER);
            col.addView(Ui.text(this, th, dayNames[d - 1],
                    Theme.TEXT_XS, th.textSecondary, false));
            CheckBox cb = Ui.checkBox(this);
            cb.setChecked(sc.days.isEmpty() || sc.days.contains(d));
            dayChecks.add(cb);
            col.addView(cb);
            daysRow.addView(col, Ui.weight(1));
        }
        card.addView(daysRow, Ui.matchWrap());

        // Once date
        final String[] onceDate = {sc.onceDate};
        LinearLayout onceRow = Ui.row(this);
        Switch onceSw = new Switch(this);
        onceSw.setText(i18n.t("Once"));
        Ui.styleSwitch(th, onceSw);
        onceSw.setChecked(onceDate[0] != null && !onceDate[0].isEmpty());
        onceRow.addView(onceSw, Ui.weight(1));
        Button dateBtn = Ui.ghostButton(this, th,
                onceDate[0] == null || onceDate[0].isEmpty()
                        ? i18n.t("Date") : onceDate[0], R.drawable.ic_calendar);
        dateBtn.setOnClickListener(v -> {
            Calendar cal = Calendar.getInstance();
            new DatePickerDialog(this, (view, y, m, d) -> {
                onceDate[0] = String.format(Locale.ROOT, "%04d-%02d-%02d", y, m + 1, d);
                dateBtn.setText(onceDate[0]);
                onceSw.setChecked(true);
            }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH),
                    cal.get(Calendar.DAY_OF_MONTH)).show();
        });
        onceRow.addView(dateBtn);
        card.addView(onceRow, Ui.matchWrap());

        Switch retry = new Switch(this);
        retry.setText(i18n.t("Retry failed downloads"));
        Ui.styleSwitch(th, retry);
        retry.setChecked(sc.retryFailed);
        card.addView(retry, Ui.matchWrap());

        card.addView(label(i18n.t("When finished")));
        Spinner onComplete = new Spinner(this);
        onComplete.setAdapter(Ui.adapter(this, th, Arrays.asList(
                i18n.t("Do nothing"), i18n.t("Show a notification"),
                i18n.t("Stop queue"))));
        Ui.styleSpinner(this, th, onComplete);
        onComplete.setSelection("notify".equals(sc.onComplete) ? 1
                : "stopQueue".equals(sc.onComplete) ? 2 : 0);
        card.addView(onComplete, Ui.matchWrap());

        long next = sc.nextStart(System.currentTimeMillis());
        if (sc.enabled && next > 0)
            card.addView(Ui.text(this, th,
                    i18n.t("Next run {time}", "time",
                            Format.date(next, i18n.code().equals("fa"), i18n.t("Today"), i18n.t("Yesterday"))),
                    Theme.TEXT_SM, th.textSecondary, false));

        LinearLayout actions = Ui.row(this);
        Button runNow = Ui.ghostButton(this, th, i18n.t("Run now"), R.drawable.ic_zap);
        runNow.setOnClickListener(v -> {
            manager.startQueue(q.id, sc.retryFailed);
            DownloadService.start(this);
            Toast.makeText(this, q.name, Toast.LENGTH_SHORT).show();
        });
        actions.addView(runNow, Ui.weight(1));
        actions.addView(Ui.gap(this, 8));
        Button save = Ui.primaryButton(this, th, i18n.t("Save schedule"), R.drawable.ic_calendar_clock);
        save.setOnClickListener(v -> {
            DownloadQueue fresh = null;
            for (DownloadQueue x : manager.db().queues()) if (x.id == q.id) fresh = x;
            if (fresh == null) return;
            Schedule s2 = fresh.schedule;
            s2.enabled = enabled.isChecked();
            s2.startTime = startTime[0];
            s2.stopTime = stopTime[0];
            List<Integer> days = new ArrayList<>();
            for (int d = 1; d <= 7; d++) if (dayChecks.get(d - 1).isChecked()) days.add(d);
            s2.days = days.size() == 7 ? new ArrayList<>() : days;
            s2.onceDate = onceSw.isChecked() ? onceDate[0] : null;
            s2.retryFailed = retry.isChecked();
            int ocPos = Math.max(0, Math.min(2, onComplete.getSelectedItemPosition()));
            s2.onComplete = new String[]{"none", "notify", "stopQueue"}[ocPos];
            manager.db().updateQueue(fresh);
            Scheduler.reschedule(this, fresh);
            Toast.makeText(this, i18n.t("{name} saved", "name", fresh.name),
                    Toast.LENGTH_SHORT).show();
            build();
        });
        actions.addView(save, Ui.weight(1));
        card.addView(Ui.spacer(this, 12));
        card.addView(actions, Ui.matchWrap());
        return card;
    }

    private interface OnTime { void picked(String hhmm); }
    private void pickTime(String current, OnTime onTime) {
        int[] hm = Schedule.parseTime(current);
        Calendar cal = Calendar.getInstance();
        int h = hm != null ? hm[0] : cal.get(Calendar.HOUR_OF_DAY);
        int m = hm != null ? hm[1] : 0;
        new TimePickerDialog(this, (view, hour, minute) ->
                onTime.picked(Schedule.formatTime(hour, minute)), h, m, true).show();
    }

    private String orDash(String t) { return t == null || t.isEmpty() ? "—" : t; }

    private TextView label(String s) {
        TextView t = Ui.text(this, th, s, Theme.TEXT_SM, th.textSecondary, true);
        t.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 4));
        return t;
    }
}
