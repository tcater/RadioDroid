package net.programmierecke.radiodroid2.players.exoplayer;

import androidx.annotation.NonNull;

import com.google.android.exoplayer2.upstream.DataSource;
import com.google.android.exoplayer2.upstream.TransferListener;

import net.programmierecke.radiodroid2.station.live.metadata.StreamMetadataDiagnostics;

import okhttp3.OkHttpClient;

public class RadioDataSourceFactory implements DataSource.Factory {

    private OkHttpClient httpClient;
    private final TransferListener transferListener;
    private IcyDataSource.IcyDataSourceListener dataSourceListener;
    private long retryTimeout;
    private long retryDelay;
    private final StreamMetadataDiagnostics.Session diagnostics;

    public RadioDataSourceFactory(@NonNull OkHttpClient httpClient,
                                  @NonNull TransferListener transferListener,
                                  @NonNull IcyDataSource.IcyDataSourceListener dataSourceListener,
                                  long retryTimeout, long retryDelay) {
        this(httpClient, transferListener, dataSourceListener, retryTimeout, retryDelay, null);
    }

    public RadioDataSourceFactory(@NonNull OkHttpClient httpClient,
                                  @NonNull TransferListener transferListener,
                                  @NonNull IcyDataSource.IcyDataSourceListener dataSourceListener,
                                  long retryTimeout,
                                  long retryDelay,
                                  StreamMetadataDiagnostics.Session diagnostics) {
        this.httpClient = httpClient;
        this.transferListener = transferListener;
        this.dataSourceListener = dataSourceListener;
        this.retryTimeout = retryTimeout;
        this.retryDelay = retryDelay;
        this.diagnostics = diagnostics;
    }

    @Override
    public DataSource createDataSource() {
        return new IcyDataSource(httpClient, transferListener, dataSourceListener, diagnostics);
    }
}
