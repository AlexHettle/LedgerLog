package io.ledgerlog.registration;

import java.util.List;

interface CheckpointObjects {
    record Ref(String key,String version) {}
    List<Ref> list(String prefix);
    byte[] read(Ref ref);
    void create(String key, byte[] bytes);
}
