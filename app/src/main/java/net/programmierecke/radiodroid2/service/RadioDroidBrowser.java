package net.programmierecke.radiodroid2.service;

import static androidx.media.utils.MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_BROWSABLE;
import static androidx.media.utils.MediaConstants.DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_PLAYABLE;
import static androidx.media.utils.MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM;
import static androidx.media.utils.MediaConstants.DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.net.Uri;
import android.os.Bundle;
import android.support.v4.media.MediaBrowserCompat;
import android.support.v4.media.MediaDescriptionCompat;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media.MediaBrowserServiceCompat;
import androidx.preference.PreferenceManager;


import net.programmierecke.radiodroid2.R;
import net.programmierecke.radiodroid2.RadioDroidApp;
import net.programmierecke.radiodroid2.station.DataRadioStation;

import java.util.ArrayList;
import java.util.List;


import static net.programmierecke.radiodroid2.Utils.resourceToUri;


public class RadioDroidBrowser {
    private static final String TAG = "RadioDroidBrowser";
    private static final String MEDIA_ID_ROOT = "__ROOT__";
    private static final String MEDIA_ID_MUSICS_FAVORITE = "__FAVORITE__";
    private static final String MEDIA_ID_MUSICS_HISTORY = "__HISTORY__";
    private static final String MEDIA_ID_MUSICS_TOP = "__TOP__";
    private static final String MEDIA_ID_MUSICS_TOP_TAGS = "__TOP_TAGS__";

    private static final char LEAF_SEPARATOR = '|';

    private final RadioDroidApp radioDroidApp;

    public RadioDroidBrowser(RadioDroidApp radioDroidApp) {
        this.radioDroidApp = radioDroidApp;
    }

   @Nullable
    public MediaBrowserServiceCompat.BrowserRoot onGetRoot(@NonNull String clientPackageName, int clientUid, @Nullable Bundle rootHints) {
       SharedPreferences sharedPref = PreferenceManager.getDefaultSharedPreferences(radioDroidApp.getApplicationContext().getApplicationContext());
       Bundle extras = new Bundle();
       extras.putInt(DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM);
       if (sharedPref.getBoolean("load_icons", false) && sharedPref.getBoolean("icons_only_favorites_style", false)) {
           Log.d(TAG, "Setting grid style for playables");
           extras.putInt(
                   DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                   DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM);
       } else {
           Log.d(TAG, "Setting list style for playables");
           extras.putInt(
                   DESCRIPTION_EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                   DESCRIPTION_EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM);
       }
//       extras.putBoolean(CONTENT_STYLE_SUPPORTED, true);
       return new MediaBrowserServiceCompat.BrowserRoot(MEDIA_ID_ROOT, extras);
    }

    public void onLoadChildren(@NonNull String parentId, @NonNull MediaBrowserServiceCompat.Result<List<MediaBrowserCompat.MediaItem>> result) {
        Resources resources = radioDroidApp.getResources();
        if (MEDIA_ID_ROOT.equals(parentId)) {
            result.sendResult(createBrowsableMediaItemsForRoot(resources));
            return;
        }

        List<MediaBrowserCompat.MediaItem> mediaItems = new ArrayList<>();

        List<DataRadioStation> stations = null;

        switch (parentId) {
            case MEDIA_ID_MUSICS_FAVORITE: {
                stations = radioDroidApp.getFavouriteManager().getList();
                break;
            }
            case MEDIA_ID_MUSICS_HISTORY: {
                stations = radioDroidApp.getHistoryManager().getList();
                break;
            }
            case MEDIA_ID_MUSICS_TOP: {

                break;
            }
        }

        if (stations != null) {
            for (DataRadioStation station : stations) {
                String id = stationId(station);
                if (android.text.TextUtils.isEmpty(id)) continue;
                MediaDescriptionCompat.Builder item = new MediaDescriptionCompat.Builder()
                        .setMediaId(parentId + LEAF_SEPARATOR + id)
                        .setTitle(station.Name)
                        .setSubtitle(station.Country);
                if (station.hasIcon()) item.setIconUri(Uri.parse(station.IconUrl));
                mediaItems.add(new MediaBrowserCompat.MediaItem(item.build(),
                        MediaBrowserCompat.MediaItem.FLAG_PLAYABLE));
            }
        }
        result.sendResult(mediaItems);
    }

    private static String stationId(DataRadioStation station) {
        if (!android.text.TextUtils.isEmpty(station.StationUuid)) return station.StationUuid;
        if (android.text.TextUtils.isEmpty(station.StreamUrl)) return null;
        return java.util.UUID.nameUUIDFromBytes(station.StreamUrl.getBytes(
                java.nio.charset.Charset.forName("UTF-8"))).toString();
    }

    @Nullable
    public DataRadioStation getStationById(@NonNull String stationId) {
        // Auto can replay an ID before browsing or after opening another category.
        for (DataRadioStation station : radioDroidApp.getFavouriteManager().getList()) {
            if (stationId.equals(stationId(station))) return station;
        }
        for (DataRadioStation station : radioDroidApp.getHistoryManager().getList()) {
            if (stationId.equals(stationId(station))) return station;
        }
        return null;
    }


    private List<MediaBrowserCompat.MediaItem> createBrowsableMediaItemsForRoot(Resources resources) {
        List<MediaBrowserCompat.MediaItem> mediaItems = new ArrayList<>();
        mediaItems.add(new MediaBrowserCompat.MediaItem(new MediaDescriptionCompat.Builder()
                .setMediaId(MEDIA_ID_MUSICS_FAVORITE)
                .setTitle(resources.getString(R.string.nav_item_starred))
                .setIconUri(resourceToUri(resources, R.drawable.ic_star_white_24))
                .build(),
                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE));

        mediaItems.add(new MediaBrowserCompat.MediaItem(new MediaDescriptionCompat.Builder()
                .setMediaId(MEDIA_ID_MUSICS_HISTORY)
                .setTitle(resources.getString(R.string.nav_item_history))
                .setIconUri(resourceToUri(resources, R.drawable.ic_star_white_24))
                .build(),
                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE));

/*        mediaItems.add(new MediaBrowserCompat.MediaItem(new MediaDescriptionCompat.Builder()
                .setMediaId(MEDIA_ID_MUSICS_TOP)
                .setTitle(resources.getString(R.string.action_top_click))
                .setIconUri(resourceToUri(resources, R.drawable.ic_restore_black_24dp))
                .build(),
                MediaBrowserCompat.MediaItem.FLAG_BROWSABLE));*/
        return mediaItems;
    }

    public static String stationIdFromMediaId(final String mediaId) {
        if (mediaId == null) {
            return "";
        }

        final int separatorIdx = mediaId.indexOf(LEAF_SEPARATOR);

        if (separatorIdx <= 0) {
            return mediaId;
        }

        return mediaId.substring(separatorIdx + 1);
    }
}
