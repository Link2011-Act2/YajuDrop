package jp.linkserver.yajudrop.transfer.quickshare;

oneway interface IQuickEvents {
    void started();
    void unavailable();
    void found(String endpoint, String alias, String target);
    void lost(String endpoint);
    void discoveryFailed();
    void offer(long session, String endpoint, String alias, String digits,
               in String[] names, in String[] types, long size);
    void connected(long session);
    void measured(long session, long nanos);
    void confirm(long session, String digits);
    void cover(long session, @nullable String preset);
    void progress(long session, long bytes, long total, int quality);
    void verifying(long session, long bytes, long total);
    void staged(long session, int index, long size, in byte[] sha256, long crc);
    void completed(long session);
    void failed(long session, int reason);
}
