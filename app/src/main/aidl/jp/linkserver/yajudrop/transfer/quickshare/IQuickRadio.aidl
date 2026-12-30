package jp.linkserver.yajudrop.transfer.quickshare;
import jp.linkserver.yajudrop.transfer.quickshare.IQuickEvents;

// Each owner is a single binding. Queued operations from an old binding must have no effect.
oneway interface IQuickRadio {
    void open(long owner, in byte[] local, IQuickEvents callback);
    void discover(long owner, boolean enabled, boolean signal);
    void stopAdvertising(long owner);
    void send(long owner, long session, String endpoint, String alias, String target, String directory, String name, long encodedSize, boolean trial, in String[] names, in String[] types, boolean message);
    void proceed(long owner, long session);
    void answer(long owner, long session, boolean allow, String directory);
    void cancel(long owner, long session);
    void close(long owner);
}
