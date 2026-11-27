package com.gathin.tvhome;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * The Details page: a film's or series' full credits and information, and people's pages, laid over the USB or
 * Trending screen (not a separate screen: Trending closes itself when another screen opens, and the USB screen keeps
 * its place this way). Back goes back through the pages opened from here, then closes the panel.
 *
 * A film page reads like end credits: title and tagline, cast (OK on a face opens that person), crew by role
 * (directed, written, produced, music, cinematography, editing...), studios and network logos, information
 * (release, languages, countries, budget, box office, distributors from Wikidata), awards (from Wikidata, wins only)
 * and the rest of its collection. A person page has the photo and biography, the films of theirs on the USB drive,
 * then what they directed, acted in and worked on.
 *
 * Runs in the host screen's own process (:usb or :trending), which ends when you leave, so nothing it loads stays.
 */
final class CreditsPanel {

    private static final int BG = 0xFF0E0E11, CARD = 0x1FFFFFFF, FOCUS = 0x40FFFFFF, DIM = 0xB3FFFFFF,
            FAINT = 0x80FFFFFF, ACCENT = 0xFF7FD6F0;

    private final Activity activity;
    private final String token;
    private final float density;
    private final Typeface inter;
    private final LruCache<String, Bitmap> images = new LruCache<String, Bitmap>(6 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };

    private FrameLayout root;
    private ScrollView scroll;
    private LinearLayout column;
    private ImageView backdrop;
    private View hostContent;
    private View focusBefore;
    private final Deque<String[]> pages = new ArrayDeque<>();   // {"film", kind, id} or {"person", id}
    private int generation;   // answers for a page you already left are dropped

    /** TMDB ids of what's on the USB drive ("movie:603", "tv:1399"), read once per process. */
    private static volatile Map<String, String> onDrive;

    CreditsPanel(Activity activity, String token) {
        this.activity = activity;
        this.token = token;
        this.density = activity.getResources().getDisplayMetrics().density;
        this.inter = activity.getResources().getFont(R.font.inter);
    }

    boolean isOpen() {
        return root != null;
    }

    /** Opens a film's or series' page ("movie" or "tv"). */
    void openFilm(String kind, int id) {
        if (id <= 0 || token == null || token.isEmpty()) return;
        attach();
        pages.push(new String[]{"film", "tv".equals(kind) ? "tv" : "movie", String.valueOf(id)});
        render();
    }

    /** Back inside the panel. False when the panel was already closed (the host handles Back then). */
    boolean back() {
        if (root == null) return false;
        pages.pop();
        if (pages.isEmpty()) close();
        else render();
        return true;
    }

    void close() {
        if (root == null) return;
        ((ViewGroup) root.getParent()).removeView(root);
        root = null;
        pages.clear();
        images.evictAll();
        generation++;
        if (hostContent instanceof ViewGroup) {
            ((ViewGroup) hostContent).setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        }
        if (focusBefore != null) focusBefore.requestFocus();
    }

    // ---- the frame ----------------------------------------------------------------------------------

    private void attach() {
        if (root != null) return;
        FrameLayout content = activity.findViewById(android.R.id.content);
        hostContent = content.getChildCount() > 0 ? content.getChildAt(0) : null;
        focusBefore = activity.getCurrentFocus();
        // The screen underneath must not take focus while the panel is up.
        if (hostContent instanceof ViewGroup) {
            ((ViewGroup) hostContent).setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        }
        root = new FrameLayout(activity);
        root.setBackgroundColor(BG);
        root.setClickable(true);
        backdrop = new ImageView(activity);
        backdrop.setScaleType(ImageView.ScaleType.CENTER_CROP);
        backdrop.setAlpha(0f);
        root.addView(backdrop, new FrameLayout.LayoutParams(-1, dp(420), Gravity.TOP | Gravity.END));
        View shade = new View(activity);
        shade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x660E0E11, 0xE60E0E11, BG}));
        root.addView(shade, new FrameLayout.LayoutParams(-1, dp(421), Gravity.TOP));
        View side = new View(activity);
        side.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{BG, 0x000E0E11}));
        root.addView(side, new FrameLayout.LayoutParams(dp(520), dp(421), Gravity.TOP | Gravity.START));
        scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setSmoothScrollingEnabled(true);
        scroll.setFillViewport(true);
        root.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        content.addView(root, new FrameLayout.LayoutParams(-1, -1));
    }

    private void render() {
        generation++;
        int gen = generation;
        String[] page = pages.peek();
        if (page == null) return;
        column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(56), dp(40), dp(56), dp(48));
        scroll.removeAllViews();
        scroll.addView(column, new ScrollView.LayoutParams(-1, -2));
        scroll.scrollTo(0, 0);
        backdrop.animate().alpha(0f).setDuration(150).start();
        TextView loading = text("Loading…", 16, DIM, false);
        column.addView(loading);
        loading.setFocusable(true);
        loading.requestFocus();
        if (page[0].equals("film")) {
            FilmInfo.film(activity, token, page[1], Integer.parseInt(page[2]), f -> {
                if (gen != generation || root == null) return;
                column.removeAllViews();
                if (f == null) {
                    column.addView(focusable(text("Couldn't load the details. Check the internet connection.", 18, DIM, false)));
                    column.getChildAt(0).requestFocus();
                    return;
                }
                showFilm(f, gen);
            });
        } else {
            FilmInfo.person(activity, token, Integer.parseInt(page[1]), p -> {
                if (gen != generation || root == null) return;
                column.removeAllViews();
                if (p == null) {
                    column.addView(focusable(text("Couldn't load this person. Check the internet connection.", 18, DIM, false)));
                    column.getChildAt(0).requestFocus();
                    return;
                }
                showPerson(p, gen);
            });
        }
    }

    // ---- film page ----------------------------------------------------------------------------------

    private void showFilm(FilmInfo.Film f, int gen) {
        if (!f.backdrop.isEmpty()) image("bd:" + f.backdrop, f.backdrop, Kind.BACKDROP, gen, b -> {
            backdrop.setImageBitmap(b);
            backdrop.animate().alpha(0.9f).setDuration(300).start();
        });

        // Header: title, facts, tagline, story. Focusable, so the page opens at the top.
        LinearLayout head = vertical();
        head.addView(text(f.title, 40, Color.WHITE, true));
        List<String> facts = new ArrayList<>();
        if (!f.year.isEmpty()) facts.add(f.year);
        if (!f.certification.isEmpty()) facts.add(f.certification);
        if (!f.runtime.isEmpty()) facts.add(f.kind.equals("tv") ? f.runtime + " an episode" : f.runtime);
        if (!f.seasons.isEmpty()) facts.add(f.seasons);
        if (!f.genres.isEmpty()) facts.add(f.genres);
        if (f.votes >= 10 && f.rating > 0) facts.add(String.format(java.util.Locale.US, "★ %.1f", f.rating));
        TextView meta = text(String.join("  ·  ", facts), 16, DIM, false);
        head.addView(meta, margins(-1, -2, 8, 0));
        if (!f.tagline.isEmpty()) {
            TextView tag = text(f.tagline, 18, ACCENT, false);
            tag.setTypeface(inter, Typeface.ITALIC);
            head.addView(tag, margins(-1, -2, 14, 0));
        }
        if (!f.overview.isEmpty()) {
            TextView story = text(f.overview, 16, 0xE6FFFFFF, false);
            story.setMaxWidth(dp(700));
            story.setLineSpacing(0, 1.2f);
            head.addView(story, margins(-2, -2, 12, 0));
        }
        String lead = leadCredits(f);
        if (!lead.isEmpty()) head.addView(text(lead, 16, Color.WHITE, true), margins(-2, -2, 14, 0));
        column.addView(focusable(head), margins(-1, -2, 0, 0));
        head.requestFocus();

        if (!f.cast.isEmpty()) {
            section("Cast");
            LinearLayout row = row();
            for (FilmInfo.Credit c : f.cast) row.addView(personCard(c, gen));
        }
        for (FilmInfo.CrewGroup g : f.crew) {
            section(g.title);
            LinearLayout row = row();
            for (FilmInfo.Credit c : g.people) row.addView(crewChip(c, gen));
        }
        if (!f.networks.isEmpty()) {
            section(f.networks.size() == 1 ? "Network" : "Networks");
            LinearLayout row = row();
            for (FilmInfo.Company c : f.networks) row.addView(logoChip(c, gen));
        }
        if (!f.studios.isEmpty()) {
            section("Studios");
            LinearLayout row = row();
            for (FilmInfo.Company c : f.studios) row.addView(logoChip(c, gen));
        }

        section("Information");
        LinearLayout info = vertical();
        column.addView(focusable(info), margins(-1, -2, 0, 0));
        fillInformation(info, f);
        // Distributors and awards arrive from Wikidata a moment later.
        LinearLayout awardsHolder = vertical();
        column.addView(awardsHolder);
        FilmInfo.wikidata(activity, f, () -> {
            if (gen != generation || root == null) return;
            fillInformation(info, f);
            if (!f.awards.isEmpty()) {
                TextView title = text("Awards won", 22, Color.WHITE, true);
                awardsHolder.addView(title, margins(-2, -2, 30, 12));
                LinearLayout list = vertical();
                int shown = Math.min(14, f.awards.size());
                for (int i = 0; i < shown; i++) {
                    list.addView(text("🏆  " + f.awards.get(i), 16, 0xE6FFFFFF, false), margins(-2, -2, i == 0 ? 0 : 6, 0));
                }
                if (f.awards.size() > shown) list.addView(text("and " + (f.awards.size() - shown) + " more", 15, FAINT, false),
                        margins(-2, -2, 6, 0));
                list.addView(text("From Wikidata, which may not list every award.", 13, FAINT, false), margins(-2, -2, 10, 0));
                awardsHolder.addView(focusable(list), margins(-1, -2, 0, 0));
            }
        });

        if (!f.collection.isEmpty()) {
            section(f.collectionName.isEmpty() ? "Collection" : f.collectionName);
            LinearLayout row = row();
            for (FilmInfo.Title t : f.collection) {
                if (t.id == f.id) continue;
                row.addView(posterCard(t, t.year, gen));
            }
        }
    }

    /** "Directed by Matt Reeves · Written by Matt Reeves, Peter Craig": the line the USB screen also shows. */
    static String leadCredits(FilmInfo.Film f) {
        List<String> parts = new ArrayList<>();
        for (FilmInfo.CrewGroup g : f.crew) {
            if (!g.title.equals("Directed by") && !g.title.equals("Written by") && !g.title.equals("Created by")) continue;
            List<String> names = new ArrayList<>();
            for (FilmInfo.Credit c : g.people) if (names.size() < 3 && !names.contains(c.name)) names.add(c.name);
            parts.add(g.title + " " + String.join(", ", names));
        }
        return String.join("  ·  ", parts);
    }

    private void fillInformation(LinearLayout info, FilmInfo.Film f) {
        info.removeAllViews();
        List<String[]> rows = new ArrayList<>();
        if (!f.originalTitle.isEmpty() && !f.originalTitle.equals(f.title)) rows.add(new String[]{"Original title", f.originalTitle});
        rows.add(new String[]{f.kind.equals("tv") ? "First aired" : "Released", f.released});
        if (!f.status.isEmpty()) rows.add(new String[]{"Status", f.status});
        rows.add(new String[]{"Original language", f.originalLanguage});
        if (!f.languages.equals(f.originalLanguage)) rows.add(new String[]{"Spoken languages", f.languages});
        rows.add(new String[]{"Countries", f.countries});
        rows.add(new String[]{"Production", names(f.studios)});
        if (!f.distributors.isEmpty()) rows.add(new String[]{"Distributed by", String.join(", ",
                f.distributors.subList(0, Math.min(6, f.distributors.size())))});
        rows.add(new String[]{"Budget", f.budget});
        rows.add(new String[]{"Box office", f.boxOffice});
        if (!f.keywords.isEmpty()) rows.add(new String[]{"Keywords", String.join(", ", f.keywords)});
        for (String[] r : rows) {
            if (r[1] == null || r[1].isEmpty()) continue;
            LinearLayout line = new LinearLayout(activity);
            line.setOrientation(LinearLayout.HORIZONTAL);
            TextView label = text(r[0], 15, FAINT, false);
            line.addView(label, new LinearLayout.LayoutParams(dp(190), -2));
            TextView value = text(r[1], 15, 0xE6FFFFFF, false);
            value.setMaxWidth(dp(620));
            line.addView(value, new LinearLayout.LayoutParams(-2, -2));
            info.addView(line, margins(-1, -2, info.getChildCount() == 0 ? 0 : 8, 0));
        }
        if (!f.wikidataLoaded) info.addView(text("Looking up distributors and awards…", 13, FAINT, false), margins(-2, -2, 10, 0));
    }

    private static String names(List<FilmInfo.Company> list) {
        List<String> n = new ArrayList<>();
        for (FilmInfo.Company c : list) n.add(c.name);
        return String.join(", ", n);
    }

    // ---- person page --------------------------------------------------------------------------------

    private void showPerson(FilmInfo.Person p, int gen) {
        LinearLayout head = new LinearLayout(activity);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView photo = roundPhoto(dp(132));
        head.addView(photo, new LinearLayout.LayoutParams(dp(132), dp(132)));
        if (!p.photo.isEmpty()) image("face:" + p.photo, p.photo, Kind.FACE, gen, photo::setImageBitmap);
        LinearLayout facts = vertical();
        facts.addView(text(p.name, 36, Color.WHITE, true));
        List<String> lines = new ArrayList<>();
        if (!p.knownFor.isEmpty()) lines.add(knownFor(p.knownFor));
        if (!p.born.isEmpty()) lines.add("Born " + p.born + (p.birthplace.isEmpty() ? "" : " in " + p.birthplace));
        if (!p.died.isEmpty()) lines.add("Died " + p.died);
        for (String l : lines) facts.addView(text(l, 16, DIM, false), margins(-2, -2, 6, 0));
        LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(-2, -2);
        fp.setMarginStart(dp(28));
        head.addView(facts, fp);
        column.addView(focusable(head), margins(-1, -2, 0, 0));
        head.requestFocus();

        if (!p.biography.isEmpty()) {
            TextView bio = text(p.biography, 16, 0xE6FFFFFF, false);
            bio.setMaxWidth(dp(820));
            bio.setLineSpacing(0, 1.2f);
            bio.setMaxLines(9);
            bio.setEllipsize(TextUtils.TruncateAt.END);
            column.addView(focusable(bio), margins(-1, -2, 22, 0));
        }

        // On the USB drive: read from the drive once (background), then this row appears above the rest.
        LinearLayout driveHolder = vertical();
        column.addView(driveHolder);
        loadDrive(() -> {
            if (gen != generation || root == null) return;
            List<FilmInfo.Title> mine = new ArrayList<>();
            List<FilmInfo.Title> all = new ArrayList<>(p.directing);
            all.addAll(p.acting);
            all.addAll(p.otherCrew);
            List<String> seen = new ArrayList<>();
            for (FilmInfo.Title t : all) {
                String key = t.kind + ":" + t.id;
                if (onDrive != null && onDrive.containsKey(key) && !seen.contains(key)) {
                    seen.add(key);
                    mine.add(t);
                }
            }
            if (mine.isEmpty()) return;
            TextView title = text("On your USB drive", 22, ACCENT, true);
            driveHolder.addView(title, margins(-2, -2, 30, 12));
            LinearLayout row = rowIn(driveHolder);
            for (FilmInfo.Title t : mine) row.addView(posterCard(t, t.role, gen));
        });

        if (!p.directing.isEmpty()) {
            section("Directed");
            LinearLayout row = row();
            for (FilmInfo.Title t : first(p.directing, 30)) row.addView(posterCard(t, t.year, gen));
        }
        if (!p.acting.isEmpty()) {
            section(p.directing.isEmpty() ? "Known for" : "Acting");
            LinearLayout row = row();
            for (FilmInfo.Title t : first(p.acting, 30)) row.addView(posterCard(t, t.role, gen));
        }
        if (!p.otherCrew.isEmpty()) {
            section(p.acting.isEmpty() && p.directing.isEmpty() ? "Known for" : "Also worked on");
            LinearLayout row = row();
            for (FilmInfo.Title t : first(p.otherCrew, 30)) row.addView(posterCard(t, t.role, gen));
        }
    }

    private static String knownFor(String dept) {
        switch (dept) {
            case "Acting": return "Actor";
            case "Directing": return "Director";
            case "Writing": return "Writer";
            case "Production": return "Producer";
            case "Sound": return "Composer and sound";
            case "Camera": return "Cinematographer";
            case "Editing": return "Editor";
            default: return dept;
        }
    }

    private static <T> List<T> first(List<T> list, int n) {
        return list.subList(0, Math.min(n, list.size()));
    }

    /** Reads which TMDB titles are on the USB drive (once per process), then runs [then] on the main thread. */
    private void loadDrive(Runnable then) {
        if (onDrive != null) {
            then.run();
            return;
        }
        android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        Executors.newSingleThreadExecutor().execute(() -> {
            Map<String, String> found = new HashMap<>();
            try {
                for (UsbLibrary.Video v : UsbLibrary.scan(activity)) {
                    Trending.Item m = UsbLibrary.cachedMatch(activity, v);
                    if (m != null && m.id > 0) found.put(("tv".equals(m.kind) ? "tv" : "movie") + ":" + m.id, v.path);
                }
            } catch (RuntimeException e) {
                android.util.Log.w("CreditsPanel", "can't read the USB drive", e);
            }
            onDrive = found;
            main.post(then);
        });
    }

    /** Forget what was on the drive (the USB screen calls this after a drive is plugged in or out). */
    static void driveChanged() {
        onDrive = null;
    }

    // ---- building blocks ----------------------------------------------------------------------------

    private void section(String title) {
        column.addView(text(title, 22, Color.WHITE, true), margins(-2, -2, 30, 12));
    }

    /** A horizontally scrolling row added to the page; returns the row to fill. */
    private LinearLayout row() {
        return rowIn(column);
    }

    private LinearLayout rowIn(LinearLayout parent) {
        HorizontalScrollView h = new HorizontalScrollView(activity);
        h.setHorizontalScrollBarEnabled(false);
        h.setClipToPadding(false);
        h.setClipChildren(false);
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setClipChildren(false);
        row.setPadding(dp(4), dp(6), dp(4), dp(6));
        h.addView(row);
        parent.addView(h, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    /** Round photo, name and character; OK opens the person. */
    private View personCard(FilmInfo.Credit c, int gen) {
        LinearLayout card = vertical();
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(8), dp(10), dp(8), dp(10));
        ImageView photo = roundPhoto(dp(84));
        card.addView(photo, new LinearLayout.LayoutParams(dp(84), dp(84)));
        if (!c.photo.isEmpty()) image("face:" + c.photo, c.photo, Kind.FACE, gen, photo::setImageBitmap);
        TextView name = text(c.name, 14, Color.WHITE, true);
        name.setGravity(Gravity.CENTER);
        name.setMaxLines(2);
        card.addView(name, margins(dp(124), -2, 10, 0));
        if (!c.role.isEmpty()) {
            TextView role = text(c.role, 12, FAINT, false);
            role.setGravity(Gravity.CENTER);
            role.setMaxLines(2);
            role.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(role, margins(dp(124), -2, 3, 0));
        }
        return clickable(card, () -> openPerson(c.id), dp(6));
    }

    /** Small photo, name and the kind of credit ("Screenplay"); OK opens the person. */
    private View crewChip(FilmInfo.Credit c, int gen) {
        LinearLayout chip = new LinearLayout(activity);
        chip.setOrientation(LinearLayout.HORIZONTAL);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setPadding(dp(10), dp(8), dp(18), dp(8));
        ImageView photo = roundPhoto(dp(44));
        chip.addView(photo, new LinearLayout.LayoutParams(dp(44), dp(44)));
        if (!c.photo.isEmpty()) image("face:" + c.photo, c.photo, Kind.FACE, gen, photo::setImageBitmap);
        LinearLayout words = vertical();
        words.addView(text(c.name, 15, Color.WHITE, true));
        if (!c.role.isEmpty()) words.addView(text(c.role, 12, FAINT, false));
        LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(-2, -2);
        wp.setMarginStart(dp(12));
        chip.addView(words, wp);
        chip.setBackground(card(false));
        return clickable(chip, () -> openPerson(c.id), dp(8));
    }

    /** A studio's or network's logo on a light chip (logos are made for light backgrounds), or its name. */
    private View logoChip(FilmInfo.Company c, int gen) {
        FrameLayout chip = new FrameLayout(activity);
        chip.setPadding(dp(16), dp(10), dp(16), dp(10));
        GradientDrawable light = new GradientDrawable();
        light.setColor(0xFFEDEDF0);
        light.setCornerRadius(dp(12));
        chip.setBackground(light);
        TextView name = text(c.name, 14, 0xFF1C1C1F, true);
        name.setGravity(Gravity.CENTER);
        chip.addView(name, new FrameLayout.LayoutParams(dp(150), dp(52), Gravity.CENTER));
        if (!c.logo.isEmpty()) {
            ImageView logo = new ImageView(activity);
            logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
            chip.addView(logo, new FrameLayout.LayoutParams(dp(150), dp(52), Gravity.CENTER));
            image("logo:" + c.logo, c.logo, Kind.LOGO, gen, b -> {
                logo.setImageBitmap(b);
                name.setVisibility(View.GONE);
            });
        }
        return clickable(chip, null, dp(8));
    }

    /** Poster, name and a second line (year or role); OK opens that film or series. */
    private View posterCard(FilmInfo.Title t, String second, int gen) {
        LinearLayout card = vertical();
        card.setPadding(dp(6), dp(6), dp(6), dp(8));
        ImageView poster = new ImageView(activity);
        poster.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable ph = new GradientDrawable();
        ph.setColor(CARD);
        ph.setCornerRadius(dp(10));
        poster.setBackground(ph);
        poster.setClipToOutline(true);
        card.addView(poster, new LinearLayout.LayoutParams(dp(120), dp(180)));
        if (!t.poster.isEmpty()) image("poster:" + t.poster, t.poster, Kind.POSTER, gen, poster::setImageBitmap);
        TextView name = text(t.name, 13, Color.WHITE, true);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(name, margins(dp(120), -2, 8, 0));
        if (second != null && !second.isEmpty()) {
            TextView s = text(second, 12, FAINT, false);
            s.setSingleLine(true);
            s.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(s, margins(dp(120), -2, 2, 0));
        }
        return clickable(card, () -> openFilm(t.kind, t.id), dp(8));
    }

    private void openPerson(int id) {
        if (id <= 0) return;
        pages.push(new String[]{"person", String.valueOf(id)});
        render();
    }

    private ImageView roundPhoto(int size) {
        ImageView photo = new ImageView(activity);
        photo.setScaleType(ImageView.ScaleType.CENTER_CROP);
        photo.setBackground(new ColorDrawable(CARD));
        photo.setOutlineProvider(UsbActivity.ROUND);
        photo.setClipToOutline(true);
        return photo;
    }

    /** Focusable with a soft highlight and a small grow on focus; OK runs [action] when there is one. */
    private View clickable(View v, Runnable action, int gap) {
        v.setFocusable(true);
        if (v.getBackground() == null || !(v instanceof FrameLayout)) v.setBackground(card(true));
        v.setOnFocusChangeListener((view, focused) -> view.animate().scaleX(focused ? 1.06f : 1f)
                .scaleY(focused ? 1.06f : 1f).setDuration(120).start());
        if (action != null) v.setOnClickListener(x -> action.run());
        ViewGroup.MarginLayoutParams lp = new ViewGroup.MarginLayoutParams(-2, -2);
        lp.setMarginEnd(gap);
        v.setLayoutParams(new LinearLayout.LayoutParams(lp));
        return v;
    }

    /** A block that only takes focus, so the remote can scroll through text sections. */
    private View focusable(View v) {
        v.setFocusable(true);
        v.setBackground(card(false));
        v.setPadding(dp(18), dp(14), dp(18), dp(14));
        return v;
    }

    /** Highlight when focused; [faintWhenIdle] = transparent otherwise, else a faint card. */
    private StateListDrawable card(boolean faintWhenIdle) {
        StateListDrawable s = new StateListDrawable();
        GradientDrawable on = new GradientDrawable();
        on.setColor(FOCUS);
        on.setCornerRadius(dp(14));
        on.setStroke(dp(2), 0x99FFFFFF);
        GradientDrawable off = new GradientDrawable();
        off.setColor(faintWhenIdle ? 0x00000000 : 0x14FFFFFF);
        off.setCornerRadius(dp(14));
        s.addState(new int[]{android.R.attr.state_focused}, on);
        s.addState(new int[]{}, off);
        return s;
    }

    private LinearLayout vertical() {
        LinearLayout l = new LinearLayout(activity);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(activity);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(inter, bold ? Typeface.BOLD : Typeface.NORMAL);
        t.setIncludeFontPadding(true);
        return t;
    }

    private LinearLayout.LayoutParams margins(int w, int h, int top, int bottom) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.topMargin = dp(top);
        p.bottomMargin = dp(bottom);
        return p;
    }

    private int dp(int v) {
        return Math.round(v * density);
    }

    // ---- images -------------------------------------------------------------------------------------

    private enum Kind { FACE, POSTER, LOGO, BACKDROP }

    private void image(String key, String path, Kind kind, int gen, java.util.function.Consumer<Bitmap> into) {
        Bitmap cached = images.get(key);
        if (cached != null) {
            into.accept(cached);
            return;
        }
        java.util.function.Consumer<Bitmap> done = b -> {
            if (b == null || gen != generation || root == null) return;
            images.put(key, b);
            into.accept(b);
        };
        switch (kind) {
            case FACE: Trending.face(path, done); break;
            case POSTER: Trending.poster(path, done); break;
            case LOGO: Trending.companyLogo(path, done); break;
            default: Trending.backdrop(path, done);
        }
    }
}
