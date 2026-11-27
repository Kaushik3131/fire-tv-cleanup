package com.gathin.tvhome;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Everything the Details page shows about a film, a series or a person, for the USB and Trending screens.
 *
 * TMDB: one request per title (credits, release dates, ids, keywords together), one per person (biography and
 * filmography), one per collection. Wikidata, found by the IMDb id TMDB gives: the distributors and the awards a
 * title won (TMDB has neither). Wikidata's awards are partial (2026-11-28: 4 of Oppenheimer's 7 Oscars), so the
 * page labels them as Wikidata's and shows wins only. All answers are kept on the TV for 30 days.
 */
final class FilmInfo {

    private static final String TAG = "FilmInfo";
    private static final long KEEP_MS = 30L * 86_400_000L;
    private static final String WIKIDATA = "https://query.wikidata.org/sparql?format=json&query=";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO = pool();

    private static ExecutorService pool() {
        ThreadPoolExecutor p = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        p.allowCoreThreadTimeOut(true);
        return p;
    }

    // ---- what is shown ------------------------------------------------------------------------------

    /** A person in a credit: cast (role = character) or crew (role = job). */
    static final class Credit {
        int id;
        String name = "", role = "", photo = "";
    }

    /** A titled list of people, e.g. "Directed by" or "Music". */
    static final class CrewGroup {
        final String title;
        final List<Credit> people = new ArrayList<>();

        CrewGroup(String title) {
            this.title = title;
        }
    }

    /** A company or TV network, with its logo when TMDB has one. */
    static final class Company {
        String name = "", logo = "", country = "";
    }

    /** A film or series in a row (collection, filmography, "on your USB drive"). */
    static final class Title {
        int id;
        String kind = "movie", name = "", year = "", poster = "", role = "";
        double popularity;
    }

    static final class Film {
        int id;
        String kind = "movie", title = "", originalTitle = "", year = "", tagline = "", overview = "";
        String runtime = "", certification = "", released = "", genres = "", languages = "", countries = "";
        String originalLanguage = "", budget = "", boxOffice = "", status = "", seasons = "", imdbId = "";
        String backdrop = "", poster = "", collectionName = "";
        int collectionId;
        double rating;
        int votes;
        final List<Credit> cast = new ArrayList<>();
        final List<CrewGroup> crew = new ArrayList<>();
        final List<Company> studios = new ArrayList<>();   // production companies (films and series)
        final List<Company> networks = new ArrayList<>();  // series only
        final List<String> keywords = new ArrayList<>();
        // Wikidata
        final List<String> distributors = new ArrayList<>();
        final List<String> awards = new ArrayList<>();      // "Academy Award for Best Director — Christopher Nolan"
        boolean wikidataLoaded;
        final List<Title> collection = new ArrayList<>();
    }

    static final class Person {
        int id;
        String name = "", photo = "", knownFor = "", born = "", died = "", birthplace = "", biography = "";
        final List<Title> acting = new ArrayList<>();
        final List<Title> directing = new ArrayList<>();    // directed (films and series)
        final List<Title> otherCrew = new ArrayList<>();    // wrote, produced, scored...
    }

    // ---- loading ------------------------------------------------------------------------------------

    static void film(Context ctx, String token, String kind, int id, Consumer<Film> done) {
        File dir = new File(ctx.getCacheDir(), "tmdb-info");
        IO.execute(() -> {
            Film f = null;
            try {
                f = "tv".equals(kind) ? parseSeries(new JSONObject(Trending.get(dir, token, "/tv/" + id
                        + "?append_to_response=aggregate_credits,content_ratings,external_ids,keywords", KEEP_MS)))
                        : parseMovie(new JSONObject(Trending.get(dir, token, "/movie/" + id
                        + "?append_to_response=credits,release_dates,external_ids,keywords", KEEP_MS)));
                if (f.collectionId > 0) {
                    try {
                        parseCollection(new JSONObject(Trending.get(dir, token, "/collection/" + f.collectionId,
                                KEEP_MS)), f);
                    } catch (IOException | JSONException e) {
                        Log.w(TAG, "collection " + f.collectionId, e);
                    }
                }
            } catch (IOException | JSONException e) {
                Log.w(TAG, kind + " " + id, e);
            }
            Film result = f;
            MAIN.post(() -> done.accept(result));
        });
    }

    /** Distributors and awards from Wikidata, added to [f]; answers on the main thread even when nothing was found. */
    static void wikidata(Context ctx, Film f, Runnable done) {
        if (f.imdbId.isEmpty()) {
            f.wikidataLoaded = true;
            done.run();
            return;
        }
        File dir = new File(ctx.getCacheDir(), "wikidata");
        String imdb = f.imdbId.replaceAll("[^a-z0-9]", "");
        IO.execute(() -> {
            List<String> dists = new ArrayList<>(), awards = new ArrayList<>();
            try {
                String q = "SELECT ?kind ?label ?who WHERE { ?f wdt:P345 \"" + imdb + "\" . "
                        + "{ ?f wdt:P750 ?d . ?d rdfs:label ?label FILTER(LANG(?label)=\"en\") BIND(\"d\" AS ?kind) } "
                        + "UNION { ?f p:P166 ?st . ?st ps:P166 ?a . ?a rdfs:label ?label FILTER(LANG(?label)=\"en\") "
                        + "OPTIONAL { ?st pq:P1346 ?w . ?w rdfs:label ?who FILTER(LANG(?who)=\"en\") } BIND(\"a\" AS ?kind) } }";
                JSONArray rows = new JSONObject(fetch(dir, WIKIDATA + Uri.encode(q), KEEP_MS))
                        .getJSONObject("results").getJSONArray("bindings");
                Map<String, List<String>> winners = new LinkedHashMap<>();
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject r = rows.getJSONObject(i);
                    String kind = value(r, "kind"), label = value(r, "label"), who = value(r, "who");
                    if (kind.equals("d")) {
                        if (!dists.contains(label)) dists.add(label);
                    } else if (!label.isEmpty()) {
                        List<String> w = winners.computeIfAbsent(label, k -> new ArrayList<>());
                        if (!who.isEmpty() && !w.contains(who)) w.add(who);
                    }
                }
                // Big awards first: Oscars, then Golden Globes, BAFTA, Cannes, Venice, Berlin; the rest after.
                List<String> labels = new ArrayList<>(winners.keySet());
                labels.sort((a, b) -> Integer.compare(awardRank(a), awardRank(b)));
                for (String l : labels) {
                    List<String> w = winners.get(l);
                    awards.add(w == null || w.isEmpty() ? l : l + " — " + String.join(", ", w));
                }
            } catch (IOException | JSONException e) {
                Log.w(TAG, "wikidata " + imdb, e);
            }
            MAIN.post(() -> {
                f.distributors.addAll(dists);
                f.awards.addAll(awards);
                f.wikidataLoaded = true;
                done.run();
            });
        });
    }

    static void person(Context ctx, String token, int id, Consumer<Person> done) {
        File dir = new File(ctx.getCacheDir(), "tmdb-info");
        IO.execute(() -> {
            Person p = null;
            try {
                p = parsePerson(new JSONObject(Trending.get(dir, token,
                        "/person/" + id + "?append_to_response=combined_credits", KEEP_MS)));
            } catch (IOException | JSONException e) {
                Log.w(TAG, "person " + id, e);
            }
            Person result = p;
            MAIN.post(() -> done.accept(result));
        });
    }

    // ---- films --------------------------------------------------------------------------------------

    private static Film parseMovie(JSONObject o) {
        Film f = common(o, "movie");
        f.title = o.optString("title");
        f.originalTitle = o.optString("original_title");
        String date = o.optString("release_date");
        f.year = date.length() >= 4 ? date.substring(0, 4) : "";
        f.released = longDate(date);
        f.runtime = minutes(o.optInt("runtime"));
        f.budget = money(o.optLong("budget"));
        f.boxOffice = money(o.optLong("revenue"));
        JSONObject coll = o.optJSONObject("belongs_to_collection");
        if (coll != null) {
            f.collectionId = coll.optInt("id");
            f.collectionName = coll.optString("name");
        }
        f.certification = movieCertification(o.optJSONObject("release_dates"));
        JSONObject ids = o.optJSONObject("external_ids");
        f.imdbId = ids != null ? clean(ids.optString("imdb_id")) : clean(o.optString("imdb_id"));
        JSONObject kw = o.optJSONObject("keywords");
        if (kw != null) addKeywords(kw.optJSONArray("keywords"), f.keywords);
        JSONObject credits = o.optJSONObject("credits");
        if (credits != null) {
            JSONArray cast = credits.optJSONArray("cast");
            for (int i = 0; cast != null && i < cast.length() && f.cast.size() < 30; i++) {
                JSONObject c = cast.optJSONObject(i);
                if (c != null) f.cast.add(credit(c, c.optString("character")));
            }
            groupCrew(credits.optJSONArray("crew"), f.crew, false);
        }
        return f;
    }

    private static Film parseSeries(JSONObject o) {
        Film f = common(o, "tv");
        f.title = o.optString("name");
        f.originalTitle = o.optString("original_name");
        String first = o.optString("first_air_date"), last = o.optString("last_air_date");
        f.year = first.length() >= 4 ? first.substring(0, 4) : "";
        boolean ended = "Ended".equals(o.optString("status")) || "Canceled".equals(o.optString("status"));
        if (!f.year.isEmpty()) {
            String to = ended && last.length() >= 4 ? last.substring(0, 4) : "";
            f.year = ended ? (to.equals(f.year) ? f.year : f.year + "–" + to) : f.year + "–";
        }
        f.released = longDate(first);
        f.status = o.optString("status");
        int seasons = o.optInt("number_of_seasons"), episodes = o.optInt("number_of_episodes");
        if (seasons > 0) f.seasons = seasons + (seasons == 1 ? " season" : " seasons")
                + (episodes > 0 ? ", " + episodes + " episodes" : "");
        JSONArray runs = o.optJSONArray("episode_run_time");
        if (runs != null && runs.length() > 0) f.runtime = minutes(runs.optInt(0));
        f.certification = tvCertification(o.optJSONObject("content_ratings"));
        JSONObject ids = o.optJSONObject("external_ids");
        if (ids != null) f.imdbId = clean(ids.optString("imdb_id"));
        JSONObject kw = o.optJSONObject("keywords");
        if (kw != null) addKeywords(kw.optJSONArray("results"), f.keywords);
        JSONArray nets = o.optJSONArray("networks");
        for (int i = 0; nets != null && i < nets.length(); i++) f.networks.add(company(nets.optJSONObject(i)));
        // Creators lead the crew, like "Directed by" for a film.
        JSONArray creators = o.optJSONArray("created_by");
        if (creators != null && creators.length() > 0) {
            CrewGroup g = new CrewGroup("Created by");
            for (int i = 0; i < creators.length(); i++) {
                JSONObject c = creators.optJSONObject(i);
                if (c != null) g.people.add(credit(c, "Creator"));
            }
            f.crew.add(g);
        }
        JSONObject credits = o.optJSONObject("aggregate_credits");
        if (credits != null) {
            JSONArray cast = credits.optJSONArray("cast");
            for (int i = 0; cast != null && i < cast.length() && f.cast.size() < 30; i++) {
                JSONObject c = cast.optJSONObject(i);
                if (c == null) continue;
                JSONArray roles = c.optJSONArray("roles");
                String role = roles != null && roles.length() > 0 ? roles.optJSONObject(0).optString("character") : "";
                int eps = c.optInt("total_episode_count");
                f.cast.add(credit(c, role + (eps > 0 ? " · " + eps + (eps == 1 ? " episode" : " episodes") : "")));
            }
            groupCrew(credits.optJSONArray("crew"), f.crew, true);
        }
        return f;
    }

    private static Film common(JSONObject o, String kind) {
        Film f = new Film();
        f.id = o.optInt("id");
        f.kind = kind;
        f.tagline = o.optString("tagline");
        f.overview = o.optString("overview");
        f.backdrop = clean(o.optString("backdrop_path"));
        f.poster = clean(o.optString("poster_path"));
        f.rating = o.optDouble("vote_average", 0);
        f.votes = o.optInt("vote_count");
        JSONArray g = o.optJSONArray("genres");
        List<String> genres = new ArrayList<>();
        for (int i = 0; g != null && i < g.length(); i++) genres.add(g.optJSONObject(i).optString("name"));
        f.genres = String.join(", ", genres);
        f.originalLanguage = languageName(o.optString("original_language"));
        JSONArray langs = o.optJSONArray("spoken_languages");
        List<String> spoken = new ArrayList<>();
        for (int i = 0; langs != null && i < langs.length(); i++) {
            JSONObject l = langs.optJSONObject(i);
            String name = l.optString("english_name", l.optString("name"));
            if (!name.isEmpty() && !spoken.contains(name)) spoken.add(name);
        }
        f.languages = String.join(", ", spoken);
        JSONArray countries = o.optJSONArray("production_countries");
        List<String> where = new ArrayList<>();
        for (int i = 0; countries != null && i < countries.length(); i++) {
            String n = countries.optJSONObject(i).optString("name");
            where.add(n.equals("United States of America") ? "United States" : n);
        }
        f.countries = String.join(", ", where);
        JSONArray companies = o.optJSONArray("production_companies");
        for (int i = 0; companies != null && i < companies.length(); i++) f.studios.add(company(companies.optJSONObject(i)));
        return f;
    }

    private static void parseCollection(JSONObject o, Film f) {
        f.collectionName = o.optString("name", f.collectionName);
        JSONArray parts = o.optJSONArray("parts");
        for (int i = 0; parts != null && i < parts.length(); i++) {
            JSONObject p = parts.optJSONObject(i);
            if (p == null) continue;
            Title t = title(p, "movie");
            if (!t.poster.isEmpty()) f.collection.add(t);
        }
        // In release order; films without a date (announced) last.
        f.collection.sort((a, b) -> (a.year.isEmpty() ? "9999" : a.year).compareTo(b.year.isEmpty() ? "9999" : b.year));
    }

    /**
     * Crew in the order a film's credits run. Writers keep their kind of credit ("Screenplay", "Novel"), producers
     * are split from executive producers, and anyone listed twice in a group is listed once.
     */
    private static void groupCrew(JSONArray crew, List<CrewGroup> into, boolean aggregate) {
        String[][] groups = {
                {"Directed by", "Director"},
                {"Written by", "Screenplay", "Writer", "Story", "Novel", "Original Story", "Characters", "Author",
                        "Book", "Comic Book", "Teleplay", "Original Concept"},
                {"Produced by", "Producer"},
                {"Executive producers", "Executive Producer"},
                {"Music", "Original Music Composer", "Music"},
                {"Cinematography", "Director of Photography"},
                {"Editing", "Editor"},
                {"Production design", "Production Design"},
                {"Costume design", "Costume Design"},
                {"Casting", "Casting"},
        };
        Map<String, CrewGroup> byTitle = new LinkedHashMap<>();
        Map<String, Set<Integer>> seen = new HashMap<>();
        for (String[] g : groups) byTitle.put(g[0], new CrewGroup(g[0]));
        for (int i = 0; crew != null && i < crew.length(); i++) {
            JSONObject c = crew.optJSONObject(i);
            if (c == null) continue;
            List<String> jobs = new ArrayList<>();
            if (aggregate) {
                JSONArray js = c.optJSONArray("jobs");
                for (int j = 0; js != null && j < js.length(); j++) jobs.add(js.optJSONObject(j).optString("job"));
            } else {
                jobs.add(c.optString("job"));
            }
            for (String job : jobs) {
                for (String[] g : groups) {
                    for (int k = 1; k < g.length; k++) {
                        if (!g[k].equals(job)) continue;
                        Set<Integer> ids = seen.computeIfAbsent(g[0], x -> new HashSet<>());
                        int id = c.optInt("id");
                        if (!ids.add(id)) continue;
                        CrewGroup group = byTitle.get(g[0]);
                        // Series list dozens of episode writers/directors: keep the leading ones.
                        if (group.people.size() >= (aggregate ? 6 : 12)) continue;
                        String role = g[0].equals("Written by") || g[0].equals("Music") ? job : "";
                        if (aggregate && c.optInt("total_episode_count") > 0 && !g[0].equals("Executive producers"))
                            role = (role.isEmpty() ? "" : role + " · ") + c.optInt("total_episode_count") + " episodes";
                        group.people.add(credit(c, role));
                    }
                }
            }
        }
        for (CrewGroup g : byTitle.values()) if (!g.people.isEmpty()) into.add(g);
    }

    // ---- people -------------------------------------------------------------------------------------

    private static Person parsePerson(JSONObject o) {
        Person p = new Person();
        p.id = o.optInt("id");
        p.name = o.optString("name");
        p.photo = clean(o.optString("profile_path"));
        p.knownFor = o.optString("known_for_department");
        p.born = longDate(o.optString("birthday"));
        p.died = longDate(o.optString("deathday"));
        p.birthplace = clean(o.optString("place_of_birth"));
        p.biography = o.optString("biography");
        JSONObject credits = o.optJSONObject("combined_credits");
        if (credits != null) {
            Set<String> seenActing = new HashSet<>(), seenDirecting = new HashSet<>(), seenOther = new HashSet<>();
            JSONArray cast = credits.optJSONArray("cast");
            for (int i = 0; cast != null && i < cast.length(); i++) {
                JSONObject c = cast.optJSONObject(i);
                if (c == null || isTalkOrNews(c)) continue;
                Title t = title(c, c.optString("media_type"));
                t.role = c.optString("character");
                if (!t.poster.isEmpty() && seenActing.add(t.kind + t.id)) p.acting.add(t);
            }
            JSONArray crew = credits.optJSONArray("crew");
            for (int i = 0; crew != null && i < crew.length(); i++) {
                JSONObject c = crew.optJSONObject(i);
                if (c == null || isTalkOrNews(c)) continue;
                Title t = title(c, c.optString("media_type"));
                t.role = c.optString("job");
                if (t.poster.isEmpty()) continue;
                if ("Director".equals(t.role)) {
                    if (seenDirecting.add(t.kind + t.id)) p.directing.add(t);
                } else if (seenOther.add(t.kind + t.id)) {
                    p.otherCrew.add(t);
                }
            }
            // Directors' films newest first (a filmography); acting and the rest by fame, so the known ones lead.
            p.directing.sort((a, b) -> b.year.compareTo(a.year));
            Collections.sort(p.acting, (a, b) -> Double.compare(b.popularity, a.popularity));
            Collections.sort(p.otherCrew, (a, b) -> Double.compare(b.popularity, a.popularity));
        }
        return p;
    }

    /** Talk shows, news and award ceremonies would bury an actor's films. */
    private static boolean isTalkOrNews(JSONObject c) {
        JSONArray g = c.optJSONArray("genre_ids");
        for (int i = 0; g != null && i < g.length(); i++) {
            int id = g.optInt(i);
            if (id == 10767 || id == 10763 || id == 10764) return true;   // talk, news, reality
        }
        return false;
    }

    // ---- small helpers ------------------------------------------------------------------------------

    private static Credit credit(JSONObject c, String role) {
        Credit p = new Credit();
        p.id = c.optInt("id");
        p.name = c.optString("name");
        p.role = role == null ? "" : role;
        p.photo = clean(c.optString("profile_path"));
        return p;
    }

    private static Company company(JSONObject c) {
        Company co = new Company();
        if (c == null) return co;
        co.name = c.optString("name");
        co.logo = clean(c.optString("logo_path"));
        co.country = c.optString("origin_country");
        return co;
    }

    private static Title title(JSONObject o, String kind) {
        Title t = new Title();
        t.id = o.optInt("id");
        t.kind = "tv".equals(kind) ? "tv" : "movie";
        t.name = o.optString(t.kind.equals("tv") ? "name" : "title");
        String date = o.optString(t.kind.equals("tv") ? "first_air_date" : "release_date");
        t.year = date.length() >= 4 ? date.substring(0, 4) : "";
        t.poster = clean(o.optString("poster_path"));
        t.popularity = o.optDouble("popularity", 0) + o.optInt("vote_count") / 200.0;
        return t;
    }

    private static void addKeywords(JSONArray list, List<String> into) {
        for (int i = 0; list != null && i < list.length() && into.size() < 12; i++) {
            String k = list.optJSONObject(i).optString("name");
            if (!k.isEmpty()) into.add(k);
        }
    }

    /** India's certificate when TMDB has one, else the United States'. */
    private static String movieCertification(JSONObject releaseDates) {
        if (releaseDates == null) return "";
        String us = "";
        JSONArray results = releaseDates.optJSONArray("results");
        for (int i = 0; results != null && i < results.length(); i++) {
            JSONObject r = results.optJSONObject(i);
            JSONArray dates = r.optJSONArray("release_dates");
            for (int j = 0; dates != null && j < dates.length(); j++) {
                String c = dates.optJSONObject(j).optString("certification");
                if (c.isEmpty()) continue;
                if ("IN".equals(r.optString("iso_3166_1"))) return c + " (India)";
                if ("US".equals(r.optString("iso_3166_1")) && us.isEmpty()) us = c;
            }
        }
        return us;
    }

    private static String tvCertification(JSONObject ratings) {
        if (ratings == null) return "";
        String us = "";
        JSONArray results = ratings.optJSONArray("results");
        for (int i = 0; results != null && i < results.length(); i++) {
            JSONObject r = results.optJSONObject(i);
            String c = r.optString("rating");
            if (c.isEmpty()) continue;
            if ("IN".equals(r.optString("iso_3166_1"))) return c + " (India)";
            if ("US".equals(r.optString("iso_3166_1"))) us = c;
        }
        return us;
    }

    private static int awardRank(String label) {
        String l = label.toLowerCase(Locale.ROOT);
        if (l.startsWith("academy award")) return 0;
        if (l.startsWith("golden globe")) return 1;
        if (l.startsWith("bafta")) return 2;
        if (l.contains("palme d") || l.contains("cannes")) return 3;
        if (l.contains("golden lion") || l.contains("venice")) return 4;
        if (l.contains("golden bear") || l.contains("berlin")) return 5;
        if (l.contains("screen actors guild") || l.contains("directors guild") || l.contains("writers guild")) return 6;
        if (l.contains("emmy")) return 1;   // for series, next to the Globes
        return 10;
    }

    private static String languageName(String iso) {
        if (iso == null || iso.isEmpty()) return "";
        String name = new Locale(iso).getDisplayLanguage(Locale.ENGLISH);
        return name.isEmpty() || name.equals(iso) ? iso : name;
    }

    private static String longDate(String iso) {
        if (iso == null || iso.length() < 10 || iso.equals("null")) return "";
        try {
            java.util.Date d = new java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(iso);
            return new java.text.SimpleDateFormat("d MMMM yyyy", Locale.ENGLISH).format(d);
        } catch (java.text.ParseException e) {
            return iso;
        }
    }

    private static String minutes(int min) {
        if (min <= 0) return "";
        return min >= 60 ? (min / 60) + "h " + (min % 60) + "m" : min + "m";
    }

    /** "$185 million", "$1.2 billion"; empty when TMDB has no figure. */
    private static String money(long usd) {
        if (usd <= 0) return "";
        if (usd >= 1_000_000_000L) return String.format(Locale.US, "$%.2f billion", usd / 1e9).replace(".00 ", " ");
        if (usd >= 1_000_000L) return String.format(Locale.US, "$%.0f million", usd / 1e6);
        return "$" + NumberFormat.getIntegerInstance(Locale.US).format(usd);
    }

    private static String clean(String s) {
        return s == null || s.equals("null") ? "" : s;
    }

    private static String value(JSONObject row, String key) {
        JSONObject v = row.optJSONObject(key);
        return v == null ? "" : v.optString("value");
    }

    /** A non-TMDB answer (Wikidata), kept on disk for maxAgeMs; offline, an older copy is used. */
    private static String fetch(File dir, String url, long maxAgeMs) throws IOException {
        File cached = new File(dir, Integer.toHexString(url.hashCode()) + ".json");
        if (cached.exists() && System.currentTimeMillis() - cached.lastModified() < maxAgeMs) return read(cached);
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(15000);
            // Wikidata asks every client to say what it is; no personal details.
            c.setRequestProperty("User-Agent", "tvhome-launcher/2.0 (personal Fire TV launcher)");
            c.setRequestProperty("Accept", "application/sparql-results+json");
            byte[] body;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                body = out.toByteArray();
            } finally {
                c.disconnect();
            }
            dir.mkdirs();
            File part = new File(dir, cached.getName() + ".part");
            try (FileOutputStream out = new FileOutputStream(part)) {
                out.write(body);
            }
            if (!part.renameTo(cached)) part.delete();
            return new String(body, StandardCharsets.UTF_8);
        } catch (IOException e) {
            if (cached.exists()) return read(cached);
            throw e;
        }
    }

    private static String read(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }
}
