package com.liskovsoft.smartyoutubetv2.common.misc.games;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.liskovsoft.mediaserviceinterfaces.ContentService;
import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup;
import com.liskovsoft.mediaserviceinterfaces.data.MediaItem;
import com.liskovsoft.sharedutils.mylogger.Log;
import com.liskovsoft.sharedutils.okhttp.OkHttpManager;
import com.liskovsoft.smartyoutubetv2.common.R;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.youtubeapi.service.YouTubeServiceManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import io.reactivex.Observable;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Every upload of a channel with its game, saved on the device. The first run reads the whole history (15 videos
 * per request), later ones only the new videos. Keeps running when the screen is closed.
 */
public class ChannelIndex {
    private static final String TAG = ChannelIndex.class.getSimpleName();
    private static final int MAX_VIDEOS = 20_000;
    private static final int FIRST_RESULTS = 200;
    private static final int SAVE_EVERY_PAGES = 40;
    private static final int RETRIES = 3;
    // Picks up what was watched on other devices
    private static final long FULL_REFRESH_MS = TimeUnit.DAYS.toMillis(7);
    private static final int THREADS = 6;
    private static final int DETAILS_BATCH = 100;
    private static final int DETAILS_MIN_HITS = 10; // per batch, otherwise the channel has no useful tags
    private static final int DETAILS_TIMEOUT_SEC = 30;
    private static final String PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false";
    private static final String PLAYER_BODY =
            "{\"videoId\":\"%s\",\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"2.20260101.00.00\",\"hl\":\"en\"}}}";
    // Everything else in the answer is dropped by the server: under 1 KB per video
    private static final String FIELDS = "videoDetails.keywords,videoDetails.shortDescription";
    @SuppressLint("StaticFieldLeak") // application context
    private static ChannelIndex sInstance;

    public static class GameVideo {
        public final Video video;
        public final String game;

        GameVideo(Video video, String game) {
            this.video = video;
            this.game = game;
        }
    }

    public interface Listener {
        /**
         * Called on the main thread, first with what is known already
         * @param complete the whole channel has been read
         */
        void onVideos(List<GameVideo> videos, boolean complete);
        void onError();
    }

    private static class Entry {
        Video video;
        JSONObject details; // null: not requested yet
    }

    private final Context mContext;
    private final String mChannelId;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    // Newest first. Used by the worker thread only.
    private Map<String, Entry> mEntries = new LinkedHashMap<>();
    private long mFullReadMs; // 0: never read to the end
    // Main thread only
    private Listener mListener;
    private boolean mRunning;
    private List<GameVideo> mPublished;
    private boolean mPublishedComplete;
    private volatile boolean mStopped;

    private ChannelIndex(Context context, String channelId) {
        mContext = context.getApplicationContext();
        mChannelId = channelId;
    }

    /** One channel at a time: opening another one stops the previous */
    public static ChannelIndex instance(Context context, String channelId) {
        if (sInstance == null || !sInstance.mChannelId.equals(channelId)) {
            if (sInstance != null) {
                sInstance.mStopped = true;
                sInstance.mListener = null;
            }
            sInstance = new ChannelIndex(context, channelId);
        }
        return sInstance;
    }

    public void start(Listener listener) {
        mListener = listener;

        if (mPublished != null) {
            listener.onVideos(mPublished, mPublishedComplete);
        }

        if (!mRunning) {
            mRunning = true;
            Thread thread = new Thread(this::run, TAG);
            thread.setPriority(Thread.MIN_PRIORITY);
            thread.start();
        }
    }

    public void removeListener() {
        mListener = null;
    }

    private void run() {
        try {
            if (mEntries.isEmpty()) {
                load();
                if (!mEntries.isEmpty()) {
                    publish();
                }
            }

            GameClassifier classifier = new GameClassifier(readGames());
            boolean changed = readChannel();
            if (changed) {
                save();
                publish();
            }
            if (!mStopped && loadDetails(classifier)) {
                save();
                publish();
            }
        } catch (Exception e) { // network, parsing, storage: keep what we have
            Log.e(TAG, "Index failed: %s", e.getMessage());
            trySave();
            mHandler.post(() -> {
                if (mListener != null && mPublished == null) {
                    mListener.onError();
                }
            });
        } finally {
            mHandler.post(() -> mRunning = false);
        }
    }

    /**
     * @return true if there is something new
     */
    private boolean readChannel() throws IOException {
        boolean full = mFullReadMs == 0 || System.currentTimeMillis() - mFullReadMs > FULL_REFRESH_MS;
        boolean firstRun = mEntries.isEmpty();
        Map<String, Entry> fresh = new LinkedHashMap<>();
        ContentService service = YouTubeServiceManager.instance().getContentService();

        // Playlist with all uploads. The Videos tab ends after about 200.
        List<MediaGroup> rows = request(() -> service.getChannelObserve("VLUU" + mChannelId.substring(2)));
        MediaGroup page = rows.isEmpty() ? null : rows.get(0);
        boolean changed = false;
        int pageNum = 0;

        while (page != null && !mStopped) {
            boolean allKnown = true;

            if (page.getMediaItems() != null) {
                for (MediaItem item : page.getMediaItems()) {
                    if (item.getVideoId() == null || fresh.containsKey(item.getVideoId())) {
                        continue;
                    }
                    Entry old = mEntries.get(item.getVideoId());
                    Entry entry = new Entry();
                    entry.video = toVideo(item);
                    if (old == null) {
                        allKnown = false;
                        changed = true;
                    } else {
                        entry.details = old.details;
                        changed |= old.video.percentWatched != entry.video.percentWatched;
                    }
                    fresh.put(item.getVideoId(), entry);
                }
            }

            pageNum++;

            if (page.getNextPageKey() == null || fresh.size() >= MAX_VIDEOS) {
                mEntries = fresh; // also forgets deleted videos
                mFullReadMs = System.currentTimeMillis();
                return true;
            }

            if (!full && allKnown) {
                mEntries = merge(fresh, mEntries);
                return changed;
            }

            if (firstRun && fresh.size() >= FIRST_RESULTS) {
                firstRun = false;
                mEntries = merge(fresh, mEntries);
                publish();
            } else if (pageNum % SAVE_EVERY_PAGES == 0) {
                mEntries = merge(fresh, mEntries);
                save();
            }

            MediaGroup current = page;
            page = request(() -> service.continueGroupObserve(current));
        }

        mEntries = merge(fresh, mEntries);
        return changed;
    }

    private static Map<String, Entry> merge(Map<String, Entry> newer, Map<String, Entry> older) {
        Map<String, Entry> result = new LinkedHashMap<>(newer);
        for (Map.Entry<String, Entry> entry : older.entrySet()) {
            if (!result.containsKey(entry.getKey())) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    private Video toVideo(MediaItem item) {
        Video video = Video.from(item);
        // Act as a normal channel video. Otherwise the player continues with the playlist of all uploads.
        video.playlistId = null;
        video.playlistParams = null;
        video.playlistIndex = -1;
        video.channelId = mChannelId;
        video.mediaItem = null; // much larger than the video itself
        return video;
    }

    private interface Source<T> {
        Observable<T> get();
    }

    private <T> T request(Source<T> source) throws IOException {
        RuntimeException error = null;
        for (int i = 0; i < RETRIES && !mStopped; i++) {
            try {
                return source.get().blockingFirst();
            } catch (RuntimeException e) { // also an empty answer
                error = e;
                try {
                    Thread.sleep(1_000L * (i + 1));
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }
        throw new IOException("Can't read the channel: " + (error != null ? error.getMessage() : "stopped"));
    }

    private List<GameVideo> classify() throws IOException {
        List<GameClassifier.Item> items = new ArrayList<>(mEntries.size());
        for (Entry entry : mEntries.values()) {
            items.add(toItem(entry));
        }

        List<String> games = new GameClassifier(readGames()).classify(items);

        List<GameVideo> result = new ArrayList<>(games.size());
        int i = 0;
        for (Entry entry : mEntries.values()) {
            result.add(new GameVideo(entry.video, games.get(i++)));
        }
        return result;
    }

    private void publish() throws IOException {
        List<GameVideo> videos = Collections.unmodifiableList(classify());
        boolean complete = mFullReadMs != 0;

        mHandler.post(() -> {
            mPublished = videos;
            mPublishedComplete = complete;
            if (mListener != null) {
                mListener.onVideos(videos, complete);
            }
        });
    }

    /**
     * Tags and descriptions of videos whose title doesn't tell the game. Newest first, until they stop helping.
     */
    private boolean loadDetails(GameClassifier classifier) throws InterruptedException {
        List<Entry> missing = new ArrayList<>();
        for (Entry entry : mEntries.values()) {
            if (entry.details == null && !classifier.isTitleEnough(entry.video.getTitle())) {
                missing.add(entry);
            }
        }

        boolean changed = false;
        ExecutorService executor = Executors.newFixedThreadPool(THREADS);

        try {
            for (int from = 0; from < missing.size() && !mStopped; from += DETAILS_BATCH) {
                List<Entry> batch = missing.subList(from, Math.min(from + DETAILS_BATCH, missing.size()));
                List<Callable<JSONObject>> tasks = new ArrayList<>();
                for (Entry entry : batch) {
                    String videoId = entry.video.videoId;
                    tasks.add(() -> fetchDetails(videoId));
                }

                List<Future<JSONObject>> results = executor.invokeAll(tasks, DETAILS_TIMEOUT_SEC, TimeUnit.SECONDS);
                int hits = 0;

                for (int i = 0; i < batch.size(); i++) {
                    try {
                        Entry entry = batch.get(i);
                        entry.details = results.get(i).get();
                        changed = true;
                        if (classifier.isDetailsEnough(toItem(entry))) {
                            hits++;
                        }
                    } catch (Exception e) { // tried again next time
                        Log.e(TAG, "No details: %s", e.getMessage());
                    }
                }

                if (hits < DETAILS_MIN_HITS) {
                    break;
                }
            }
        } finally {
            executor.shutdownNow();
        }

        return changed;
    }

    private static JSONObject fetchDetails(String videoId) throws IOException, JSONException {
        // The plain client: no account data is sent
        Request request = new Request.Builder()
                .url(PLAYER_URL)
                .header("X-Goog-FieldMask", FIELDS)
                .post(RequestBody.create(MediaType.parse("application/json"), String.format(PLAYER_BODY, videoId)))
                .build();

        try (Response response = OkHttpManager.instance().getClient().newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                throw new IOException("Details request failed: " + response.code());
            }

            JSONObject details = new JSONObject(response.body().string()).optJSONObject("videoDetails");
            JSONArray keywords = details != null ? details.optJSONArray("keywords") : null;
            String description = details != null ? details.optString("shortDescription") : "";

            return new JSONObject()
                    .put("t", keywords != null ? keywords : new JSONArray())
                    .put("d", GameClassifier.relevantPart(description));
        }
    }

    private static GameClassifier.Item toItem(Entry entry) {
        List<String> tags = new ArrayList<>();
        String description = null;

        if (entry.details != null) {
            JSONArray keywords = entry.details.optJSONArray("t");
            for (int i = 0; keywords != null && i < keywords.length(); i++) {
                tags.add(keywords.optString(i));
            }
            description = entry.details.optString("d");
        }

        return new GameClassifier.Item(entry.video.getTitle(), tags, description);
    }

    private List<String> readGames() throws IOException {
        return readLines(mContext.getResources().openRawResource(R.raw.games));
    }

    private static List<String> readLines(InputStream stream) throws IOException {
        List<String> result = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, "UTF-8"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                result.add(line);
            }
        }
        return result;
    }

    private File getFile() {
        File dir = new File(mContext.getFilesDir(), "channel_games");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return new File(dir, mChannelId + ".jsonl");
    }

    /** First line: time of the last full read. Then a video per line. */
    private void load() throws IOException {
        File file = getFile();
        if (!file.exists()) {
            return;
        }

        try {
            List<String> lines = readLines(new FileInputStream(file));
            Map<String, Entry> entries = new LinkedHashMap<>();
            for (String line : lines.subList(1, lines.size())) {
                JSONObject json = new JSONObject(line);
                Entry entry = new Entry();
                entry.video = Video.fromString(json.getString("v"));
                entry.details = json.optJSONObject("d");
                if (entry.video != null && entry.video.videoId != null) {
                    entries.put(entry.video.videoId, entry);
                }
            }
            mEntries = entries;
            mFullReadMs = Long.parseLong(lines.get(0));
        } catch (JSONException | RuntimeException e) { // damaged: read the channel again
            Log.e(TAG, "Bad index file: %s", e.getMessage());
            mEntries = new LinkedHashMap<>();
            mFullReadMs = 0;
        }
    }

    private void save() throws IOException {
        File file = getFile();
        File temp = new File(file.getPath() + ".tmp");

        try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(temp), "UTF-8"))) {
            writer.write(String.valueOf(mFullReadMs));
            writer.newLine();
            for (Entry entry : mEntries.values()) {
                writer.write(new JSONObject().put("v", entry.video.toString()).putOpt("d", entry.details).toString());
                writer.newLine();
            }
        } catch (JSONException e) {
            throw new IOException(e);
        }

        if (!temp.renameTo(file)) {
            throw new IOException("Can't replace " + file);
        }
    }

    private void trySave() {
        try {
            if (!mEntries.isEmpty()) {
                save();
            }
        } catch (IOException e) {
            Log.e(TAG, "Can't save: %s", e.getMessage());
        }
    }
}
