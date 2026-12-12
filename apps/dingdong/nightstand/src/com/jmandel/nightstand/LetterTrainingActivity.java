package com.jmandel.nightstand;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Bundle;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.TabStopSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Spinner;
import android.widget.EditText;
import android.widget.TextView;

import com.google.mlkit.vision.digitalink.common.Point;
import com.google.mlkit.vision.digitalink.common.Stroke;
import com.google.mlkit.vision.digitalink.recognition.Ink;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** A silent handwriting pad for testing the clock's recognition and teaching it new examples. */
public class LetterTrainingActivity extends Activity {
    // Each sentence is two short words. Together they exercise A–Z.
    private static final String[] SENTENCES = {
            "Time flies", "Birds sing", "Waves crash", "Foxes jump", "Quartz glows", "Keys click"
    };

    private LetterSamples samples;
    private Handwriting reader;
    private Surface sheet;
    private TextView prompt, hint, distribution;
    private LinearLayout previews;
    private Button undo, save, clear, fullList;
    private static final int CUSTOM = 1;
    private static final int PER_PAGE = 6;
    private int step, mode, revision, page;
    private String custom;
    private Spinner picker;
    private String letters;
    private boolean testing;
    private final List<Ink.Stroke> testStrokes = new ArrayList<>(), trainStrokes = new ArrayList<>();
    private List<Ink.Stroke> strokes;
    private final Map<List<Ink.Stroke>, CompletableFuture<List<Handwriting.Reading>>> readings = new HashMap<>();
    private List<Ink> groups = List.of();
    private final Runnable processInk = () -> {
        if (testing) readTest();
        else group();
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        samples = new LetterSamples(this);
        reader = new Handwriting(this);
        step = getPreferences(MODE_PRIVATE).getInt("sentence", 0);
        custom = getPreferences(MODE_PRIVATE).getString("customPhrase", "");
        sheet = new Surface();
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setGravity(Gravity.CENTER_HORIZONTAL);
        sheet.setOnApplyWindowInsetsListener((v, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(dp(12) + bars.left, bars.top, dp(12) + bars.right, dp(6) + bars.bottom);
            return insets;
        });
        setContentView(sheet);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        sheet.addView(header, new LinearLayout.LayoutParams(-1, -2));
        RadioGroup tabs = new RadioGroup(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        header.addView(tabs, new LinearLayout.LayoutParams(0, -2, 2));
        RadioButton test = tab(tabs, "Test");
        RadioButton train = tab(tabs, "Train");
        button(header, "Exit", this::finish);

        picker = new Spinner(this);
        List<String> modes = new ArrayList<>();
        modes.add("Sentence practice");
        modes.add("Your own phrase…");
        for (char c = 'A'; c <= 'Z'; c++) modes.add("Practice " + c);
        picker.setAdapter(new ArrayAdapter<>(this, R.layout.handwriting_choice, modes));
        sheet.addView(picker);
        prompt = text(46);
        sheet.addView(prompt);
        hint = text(15);
        sheet.addView(hint);
        distribution = text(27);
        distribution.setGravity(Gravity.TOP | Gravity.START);
        distribution.setPadding(dp(12), dp(4), dp(12), 0);
        distribution.setLineSpacing(dp(3), 1);
        // Keep this area available for ink, including dots and drags over a candidate.
        sheet.addView(distribution, new LinearLayout.LayoutParams(-1, 0, 1));
        previews = new LinearLayout(this);
        sheet.addView(previews, new LinearLayout.LayoutParams(-1, dp(82)));
        LinearLayout actions = new LinearLayout(this);
        sheet.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        undo = button(actions, "Undo stroke", this::undo);
        fullList = button(actions, "Full list", () -> {
            AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Estimated shares of top readings")
                    .setMessage(distribution.getText()).setPositiveButton("Done", null).show();
            TextView message = dialog.findViewById(android.R.id.message);
            message.setTextSize(27);
        });
        distribution.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> checkListFits());
        clear = button(actions, "Clear", this::reset);
        save = button(actions, "Save phrase", this::save);
        picker.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (testing || mode == pos) return;
                if (pos == CUSTOM && custom.isEmpty()) {
                    editPhrase();
                } else {
                    mode = pos;
                    reset();
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        Draft draft = (Draft) getLastNonConfigurationInstance();
        if (draft != null) {
            mode = draft.mode;
            testStrokes.addAll(draft.testStrokes);
            trainStrokes.addAll(draft.trainStrokes);
            sheet.referenceWidth = draft.width;
            sheet.referenceHeight = draft.height;
            picker.setSelection(mode);
        }
        tabs.setOnCheckedChangeListener((row, id) -> selectMode(id == test.getId()));
        tabs.check(draft == null || draft.testing ? test.getId() : train.getId());
    }

    private static class Draft {
        int mode, width, height;
        boolean testing;
        List<Ink.Stroke> testStrokes, trainStrokes;
    }

    @Override public Object onRetainNonConfigurationInstance() {
        Draft draft = new Draft();
        draft.mode = mode;
        draft.width = sheet.referenceWidth;
        draft.height = sheet.referenceHeight;
        draft.testing = testing;
        draft.testStrokes = new ArrayList<>(testStrokes);
        draft.trainStrokes = new ArrayList<>(trainStrokes);
        return draft;
    }

    @Override protected void onDestroy() {
        revision++;
        sheet.removeCallbacks(processInk);
        reader.close();
        super.onDestroy();
    }

    private TextView text(int size) {
        TextView t = new TextView(this);
        t.setGravity(Gravity.CENTER);
        t.setTextSize(size);
        return t;
    }

    private Button button(LinearLayout row, String title, Runnable action) {
        Button b = new Button(this);
        b.setText(title);
        b.setAllCaps(false);
        b.setOnClickListener(v -> action.run());
        row.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
        return b;
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    private RadioButton tab(RadioGroup tabs, String label) {
        RadioButton tab = new RadioButton(this);
        tab.setId(View.generateViewId());
        tab.setText(label);
        tab.setMinHeight(dp(48));
        tabs.addView(tab, new RadioGroup.LayoutParams(0, -2, 1));
        return tab;
    }

    private void selectMode(boolean test) {
        testing = test;
        strokes = testing ? testStrokes : trainStrokes;
        readings.clear();
        sheet.current = null;
        picker.setVisibility(testing ? View.GONE : View.VISIBLE);
        previews.setVisibility(testing ? View.GONE : View.VISIBLE);
        save.setVisibility(testing ? View.GONE : View.VISIBLE);
        clear.setVisibility(testing ? View.VISIBLE : View.GONE);
        prompt.setMaxLines(testing ? 2 : Integer.MAX_VALUE);
        prompt.setEllipsize(testing ? TextUtils.TruncateAt.END : null);
        if (testing) {
            prompt.setText("");
            prompt.setOnClickListener(null);
            prompt.setClickable(false);
            sheet.setContentDescription("Handwriting test pad");
        } else {
            updatePrompt();
        }
        changed();
    }

    private void updatePrompt() {
        String text;
        if (mode == 0) text = SENTENCES[step] + ".";
        else if (mode == CUSTOM) text = custom;
        else text = Character.toString((char) ('A' + mode - 2));
        letters = PodcastMatch.normalize(text);
        prompt.setText(text);
        prompt.setOnClickListener(mode == CUSTOM ? v -> editPhrase() : null);
        prompt.setClickable(mode == CUSTOM);
        save.setText(mode == 0 ? "Save sentence & next" : mode == CUSTOM ? "Save phrase" : "Save " + text);
        sheet.setContentDescription("Write " + text + " anywhere");
    }

    private void editPhrase() {
        EditText field = new EditText(this);
        field.setSingleLine();
        field.setHint("Sentence or part of a podcast title");
        field.setText(custom);
        field.selectAll();
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Practice a phrase")
                .setView(field).setPositiveButton("Practice", null)
                .setNegativeButton("Cancel", null).create();
        dialog.setOnDismissListener(unused -> picker.setSelection(mode));
        dialog.setOnShowListener(unused -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String phrase = field.getText().toString().trim();
            if (PodcastMatch.normalize(phrase).isEmpty()) {
                field.setError("Enter a phrase with letters or numbers");
                return;
            }
            custom = phrase;
            mode = CUSTOM;
            getPreferences(MODE_PRIVATE).edit().putString("customPhrase", phrase).apply();
            reset();
            dialog.dismiss();
        }));
        dialog.show();
    }

    private void reset() {
        page = 0;
        strokes.clear();
        readings.clear();
        sheet.current = null;
        if (!testing) updatePrompt();
        changed();
    }

    private void changed() {
        revision++;
        sheet.removeCallbacks(processInk);
        groups = List.of();
        distribution.setText("");
        fullList.setVisibility(View.GONE);
        previews.removeAllViews();
        save.setEnabled(false);
        boolean removeSaved = !testing && strokes.isEmpty() && mode > CUSTOM && samples.count(letters) > 0;
        undo.setText(removeSaved ? "Remove last saved " + letters : "Undo stroke");
        undo.setEnabled(!strokes.isEmpty() || removeSaved);
        sheet.finished.reset();
        for (Ink.Stroke s : strokes) append(sheet.finished, s.getPoints());
        sheet.active.reset();
        sheet.invalidate();
        if (testing) {
            clear.setEnabled(!strokes.isEmpty());
            if (strokes.isEmpty()) {
                prompt.setText("Write anywhere");
                hint.setText("Write a letter or phrase. Skip spaces and pause to see the reading.");
            } else {
                if (strokes.size() == 1) prompt.setText("");
                hint.setText(reader.isReady() ? "Reading…" : "Preparing handwriting recognition…");
                sheet.postDelayed(processInk, Handwriting.PEN_UP_MS);
            }
        } else {
            hint.setText(mode == CUSTOM ? "Write the letters in order anywhere, at any size. Skip spaces. Tap the phrase to change it."
                    : "Write the letters in order anywhere, at any size. Skip spaces. Finish each letter’s strokes before the next.");
            if (strokes.size() >= letters.length()) sheet.postDelayed(processInk, 550);
        }
    }

    private void readTest() {
        int request = revision;
        List<CompletableFuture<List<Handwriting.Reading>>> parts = new ArrayList<>();
        int start = 0;
        long lastUp = 0;
        for (int i = 0; i < strokes.size(); i++) {
            List<Ink.Point> points = strokes.get(i).getPoints();
            if (i > 0 && points.get(0).getTimestamp() - lastUp >= Handwriting.PEN_UP_MS) {
                parts.add(readPart(start, i));
                start = i;
            }
            lastUp = points.get(points.size() - 1).getTimestamp();
        }
        parts.add(readPart(start, strokes.size()));
        readings.values().retainAll(parts);
        CompletableFuture.allOf(parts.toArray(new CompletableFuture<?>[0])).thenRun(() -> {
            if (request != revision) return;
            List<List<Handwriting.Reading>> chunks = new ArrayList<>();
            boolean any = false;
            for (var part : parts) {
                List<Handwriting.Reading> options = part.join();
                any |= !options.isEmpty();
                chunks.add(options.isEmpty() ? List.of(new Handwriting.Reading("?", 1)) : options);
            }
            if (any) {
                List<Handwriting.Reading> guesses = PodcastMatch.sequences(chunks);
                prompt.setText(guesses.get(0).text);
                showDistribution(guesses);
            } else {
                prompt.setText("Couldn’t read that");
                hint.setText(reader.isReady() ? "Try again, or teach a letter in Train."
                        : "Connect to download the English model, or teach a letter in Train.");
            }
        });
    }

    private void showDistribution(List<Handwriting.Reading> guesses) {
        hint.setText("Estimated shares of top readings");
        int[] tenths = Handwriting.shareTenths(guesses);
        NumberFormat percent = NumberFormat.getPercentInstance();
        percent.setMinimumFractionDigits(1);
        percent.setMaximumFractionDigits(1);
        SpannableStringBuilder lines = new SpannableStringBuilder();
        for (int i = 0; i < guesses.size(); i++) {
            if (i > 0) lines.append('\n');
            lines.append(percent.format(tenths[i] / 1000.0)).append('\t').append(guesses.get(i).text);
        }
        int column = Math.round(distribution.getPaint().measureText(percent.format(1))) + dp(16);
        lines.setSpan(new TabStopSpan.Standard(column), 0, lines.length(), Spanned.SPAN_PARAGRAPH);
        distribution.setText(lines);
        distribution.post(this::checkListFits);
    }

    private void checkListFits() {
        Layout layout = distribution.getLayout();
        int height = distribution.getHeight() - distribution.getCompoundPaddingTop()
                - distribution.getCompoundPaddingBottom();
        boolean clipped = distribution.length() > 0 && layout != null && layout.getHeight() > height;
        fullList.setVisibility(clipped ? View.VISIBLE : View.GONE);
    }

    private CompletableFuture<List<Handwriting.Reading>> readPart(int start, int end) {
        return readings.computeIfAbsent(new ArrayList<>(strokes.subList(start, end)), part -> {
            Ink.Builder ink = Ink.builder();
            for (Ink.Stroke stroke : part) ink.addStroke(stroke);
            CompletableFuture<List<Handwriting.Reading>> result = new CompletableFuture<>();
            reader.readForTest(ink.build(), result::complete);
            return result;
        });
    }

    private void group() {
        int request = revision;
        new TrainingPhrase(strokes, letters).align(reader, readings).thenAccept(result -> {
            if (request != revision || result.isEmpty()) return;
            groups = result;
            showGroups();
        });
    }

    private void showGroups() {
        previews.removeAllViews();
        if (groups.size() > PER_PAGE) pageButton("‹", -1, page > 0);
        for (int i = page * PER_PAGE; i < Math.min((page + 1) * PER_PAGE, groups.size()); i++) {
            final int index = i;
            View preview = new Thumbnail(groups.get(i), letters.charAt(i));
            if (groups.size() > 1) preview.setOnClickListener(v -> adjust(Math.min(index, groups.size() - 2)));
            previews.addView(preview, new LinearLayout.LayoutParams(0, -1, 1));
        }
        if (groups.size() > PER_PAGE) pageButton("›", 1, (page + 1) * PER_PAGE < groups.size());
        hint.setText(groups.size() > 1 ? "Keep writing or save the whole entry. Tap a sample to adjust its stroke grouping."
                : samples.count(letters) + " saved examples. Add any remaining strokes, then save.");
        save.setEnabled(true);
    }

    private void pageButton(String text, int direction, boolean enabled) {
        Button b = new Button(this);
        b.setText(text);
        b.setContentDescription(direction < 0 ? "Previous samples" : "Next samples");
        b.setEnabled(enabled);
        b.setOnClickListener(v -> { page += direction; showGroups(); });
        previews.addView(b, new LinearLayout.LayoutParams(dp(48), -1));
    }

    /** Move a boundary between two letters while retaining their original stroke order. */
    private void adjust(int left) {
        int size = groups.get(left).getStrokes().size();
        int total = size + groups.get(left + 1).getStrokes().size();
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(letters.charAt(left) + "  /  " + letters.charAt(left + 1))
                .setPositiveButton("Give one stroke to " + letters.charAt(left), (d, w) -> moveBoundary(left, size + 1))
                .setNegativeButton("Give one stroke to " + letters.charAt(left + 1), (d, w) -> moveBoundary(left, size - 1))
                .setNeutralButton("Cancel", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(size + 1 < total);
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(size > 1);
    }

    private void moveBoundary(int left, int leftCount) {
        int start = 0;
        for (int k = 0; k < left; k++) start += groups.get(k).getStrokes().size();
        int total = groups.get(left).getStrokes().size() + groups.get(left+1).getStrokes().size();
        List<Ink.Stroke> pair = strokes.subList(start, start + total);
        Ink.Builder first = Ink.builder(), second = Ink.builder();
        for (int i = 0; i < pair.size(); i++) (i < leftCount ? first : second).addStroke(pair.get(i));
        groups.set(left, first.build());
        groups.set(left + 1, second.build());
        showGroups();
    }

    private void save() {
        if (!samples.save(letters, groups)) {
            hint.setText("Each sample needs a drawn letter. Add a stroke or adjust the split.");
            return;
        }
        if (mode == 0) {
            step = (step + 1) % SENTENCES.length;
            getPreferences(MODE_PRIVATE).edit().putInt("sentence", step).apply();
        }
        reset();
    }

    private void undo() {
        if (!strokes.isEmpty()) strokes.remove(strokes.size() - 1);
        else if (!testing && mode > CUSTOM) samples.undo(letters);
        changed();
    }

    private final class Thumbnail extends View {
        private final char letter;
        private final Path path = new Path();
        private final android.graphics.RectF bounds = new android.graphics.RectF();
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Thumbnail(Ink ink, char letter) {
            super(LetterTrainingActivity.this);
            this.letter = letter;
            for (Stroke stroke : ink.getStrokes()) append(path, stroke.getPointsInGlobalCoordinates());
            path.computeBounds(bounds, true);
            setContentDescription("Sample for " + letter);
        }

        @Override protected void onDraw(Canvas canvas) {
            float labelHeight = dp(34);
            float scale = Math.min((getWidth() - dp(12)) / Math.max(1f, bounds.width()),
                    (getHeight() - labelHeight - dp(8)) / Math.max(1f, bounds.height()));
            if (scale <= 0) return;
            canvas.save();
            canvas.translate(getWidth()/2f, (getHeight()-labelHeight)/2f);
            canvas.scale(scale, scale);
            canvas.translate(-bounds.centerX(), -bounds.centerY());
            paint.setColor(Color.WHITE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2) / scale);
            canvas.drawPath(path, paint);
            canvas.restore();
            paint.setStyle(Paint.Style.FILL);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(dp(27));
            canvas.drawText(String.valueOf(letter), getWidth()/2f, getHeight()-dp(5), paint);
        }
    }

    private static void append(Path path, List<? extends Point> points) {
        Point first = points.get(0);
        path.moveTo(first.getX(), first.getY());
        for (Point p : points) path.lineTo(p.getX(), p.getY());
    }

    /** Drags anywhere draw, including drags that start over a control. Ordinary taps activate controls. */
    private final class Surface extends LinearLayout {
        final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path finished = new Path(), active = new Path();
        final int slop = ViewConfiguration.get(LetterTrainingActivity.this).getScaledTouchSlop();
        Ink.Stroke.Builder current;
        int referenceWidth, referenceHeight;
        float downX, downY;
        long downTime;

        Surface() {
            super(LetterTrainingActivity.this);
            setBackgroundColor(Color.rgb(24,24,24));
            setWillNotDraw(false);
            pen.setColor(Color.WHITE);
            pen.setStyle(Paint.Style.STROKE);
            pen.setStrokeWidth(dp(3));
            pen.setStrokeCap(Paint.Cap.ROUND);
            pen.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getX();
                    downY = e.getY();
                    downTime = e.getEventTime();
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (Math.hypot(e.getX() - downX, e.getY() - downY) > slop) {
                        begin();
                        points(e);
                        return true;
                    }
                    break;
            }
            return false;
        }

        private void begin() {
            revision++;
            removeCallbacks(processInk);
            save.setEnabled(false);
            if (referenceWidth == 0) {
                referenceWidth = getWidth();
                referenceHeight = getHeight();
            }
            current = Ink.Stroke.builder();
            active.reset();
            active.moveTo(toInkX(downX), toInkY(downY));
            point(downX, downY, downTime);
        }

        private float scale() {
            return Math.min((float) getWidth() / referenceWidth, (float) getHeight() / referenceHeight);
        }
        private float offsetX() { return (getWidth() - referenceWidth * scale()) / 2f; }
        private float offsetY() { return (getHeight() - referenceHeight * scale()) / 2f; }
        private float toInkX(float x) { return (x - offsetX()) / scale(); }
        private float toInkY(float y) { return (y - offsetY()) / scale(); }

        private void point(float x, float y, long time) {
            float inkX = toInkX(x), inkY = toInkY(y);
            current.addPoint(Ink.Point.create(inkX, inkY, time));
            active.lineTo(inkX, inkY);
        }

        private void points(MotionEvent e) {
            for (int i = 0; i < e.getHistorySize(); i++) point(e.getHistoricalX(i), e.getHistoricalY(i), e.getHistoricalEventTime(i));
            point(e.getX(), e.getY(), e.getEventTime());
            invalidate();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    begin();
                    break;
                case MotionEvent.ACTION_MOVE:
                case MotionEvent.ACTION_UP:
                    if (current == null) break;
                    points(e);
                    if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                        strokes.add(current.build());
                        current = null;
                        changed();
                    }
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_CANCEL:
                    current = null;
                    changed();
                    break;
            }
            return true;
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (referenceWidth == 0) return;
            canvas.save();
            canvas.translate(offsetX(), offsetY());
            canvas.scale(scale(), scale());
            canvas.drawPath(finished, pen);
            canvas.drawPath(active, pen);
            canvas.restore();
        }
    }
}
