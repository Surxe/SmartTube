package com.liskovsoft.smartyoutubetv2.common.misc.games;

import android.content.Context;
import android.content.SharedPreferences;

import com.liskovsoft.smartyoutubetv2.common.R;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.VideoGroup;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.service.VideoStateService;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.service.VideoStateService.State;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.ChannelPresenter;
import com.liskovsoft.smartyoutubetv2.common.misc.games.ChannelIndex.GameVideo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Splits the videos of a channel into one row per game, sorted and filtered as the user chose.
 */
public class ChannelGames {
    public static final int SORT_RECENT = 0;
    public static final int SORT_RANDOM = 1;
    public static final int SHOW_ALL = 0;
    public static final int SHOW_WATCHED = 1;
    public static final int SHOW_NOT_WATCHED = 2;
    /** Picked from all videos of the game */
    private static final int RANDOM_VIDEOS = 200;
    private static final float WATCHED_PERCENT = 80;
    private static final String KEY_SORT = "sort";
    private static final String KEY_SHOW = "show";
    private final Context mContext;
    private final SharedPreferences mPrefs;

    public ChannelGames(Context context) {
        mContext = context.getApplicationContext();
        mPrefs = mContext.getSharedPreferences("channel_games", Context.MODE_PRIVATE);
    }

    public int getSort() {
        return mPrefs.getInt(KEY_SORT, SORT_RECENT);
    }

    public void setSort(int sort) {
        mPrefs.edit().putInt(KEY_SORT, sort).apply();
    }

    public int getShow() {
        return mPrefs.getInt(KEY_SHOW, SHOW_ALL);
    }

    public void setShow(int show) {
        mPrefs.edit().putInt(KEY_SHOW, show).apply();
    }

    /**
     * A button that looks like a video card
     */
    public static Video createCard(String title, String subtitle, String imageUrl, Runnable action) {
        Video card = new Video();
        card.title = title;
        card.secondTitle = subtitle;
        card.cardImageUrl = imageUrl;
        card.action = action;
        return card;
    }

    /**
     * Opens the videos of the channel grouped by game
     */
    public static Video createOpenCard(Context context, Video channel) {
        return createCard(context.getString(R.string.games_open), context.getString(R.string.games_open_desc), channel.cardImageUrl,
                () -> ChannelPresenter.instance(context).openChannelGames(channel));
    }

    /**
     * Recent: the game played last comes first. Random: the game with most videos comes first.
     * Unknown games are always last.
     */
    public List<VideoGroup> toRows(List<GameVideo> videos) {
        syncWatched(videos);

        Map<String, List<Video>> games = new LinkedHashMap<>();
        List<Video> other = new ArrayList<>();

        for (GameVideo item : videos) {
            if (!isShown(item.video)) {
                continue;
            }
            if (item.game == null) {
                other.add(item.video);
                continue;
            }
            List<Video> game = games.get(item.game);
            if (game == null) {
                game = new ArrayList<>();
                games.put(item.game, game);
            }
            game.add(item.video);
        }

        List<Map.Entry<String, List<Video>>> ordered = new ArrayList<>(games.entrySet());
        if (getSort() == SORT_RANDOM) {
            Collections.sort(ordered, (o1, o2) -> o2.getValue().size() - o1.getValue().size());
        }

        List<VideoGroup> result = new ArrayList<>();
        for (Map.Entry<String, List<Video>> game : ordered) {
            result.add(toRow(game.getKey(), game.getValue()));
        }
        if (!other.isEmpty()) {
            result.add(toRow(mContext.getString(R.string.games_other), other));
        }
        return result;
    }

    private VideoGroup toRow(String title, List<Video> videos) {
        int total = videos.size();
        String count = String.valueOf(total);

        if (getSort() == SORT_RANDOM) {
            Collections.shuffle(videos);
            if (total > RANDOM_VIDEOS) {
                videos = new ArrayList<>(videos.subList(0, RANDOM_VIDEOS));
                count = mContext.getString(R.string.games_random_count, RANDOM_VIDEOS, total);
            }
        }

        VideoGroup row = VideoGroup.from(videos);
        // Overwrite what was taken from the row these videos were in before
        row.setId(row.hashCode());
        row.setTitle(title + " (" + count + ")");
        row.setPosition(-1);
        for (Video video : videos) {
            video.setGroup(row);
            video.groupPosition = -1;
        }
        return row;
    }

    /** The saved progress is from YouTube. Add what was watched here since then. */
    private void syncWatched(List<GameVideo> videos) {
        Map<String, State> states = new HashMap<>();
        for (State state : VideoStateService.instance(mContext).getStates()) {
            states.put(state.video.videoId, state);
        }

        for (GameVideo item : videos) {
            State state = states.get(item.video.videoId);
            if (state != null) {
                float saved = item.video.percentWatched;
                item.video.sync(state);
                item.video.percentWatched = Math.max(saved, item.video.percentWatched);
            }
        }
    }

    private boolean isShown(Video video) {
        boolean watched = video.percentWatched >= WATCHED_PERCENT;
        int show = getShow();
        return show == SHOW_ALL || (show == SHOW_WATCHED) == watched;
    }
}
