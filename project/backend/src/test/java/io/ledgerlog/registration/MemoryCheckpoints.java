package io.ledgerlog.registration;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

class MemoryCheckpoints implements CheckpointObjects {
    final Map<String,byte[]> data=new ConcurrentHashMap<>();
    final AtomicBoolean crashAfterUpload=new AtomicBoolean();
    final AtomicReference<Runnable> onList=new AtomicReference<>();
    private final AdminWorkflowTest.MemoryStore registry;
    MemoryCheckpoints(AdminWorkflowTest.MemoryStore registry) { this.registry=registry; }
    public List<Ref> list(String prefix) {
        var hook=onList.getAndSet(null);
        if (hook!=null) hook.run();
        var refs=new ArrayList<Ref>();
        data.keySet().stream().filter(k->k.startsWith(prefix)).forEach(k->refs.add(new Ref(k,"v1")));
        if ("registry/".equals(prefix)) registry.objects.keySet().forEach(s->refs.add(new Ref(S3RegistryStore.path(s,1),"r1")));
        return refs;
    }
    public byte[] read(Ref ref) { return data.get(ref.key()); }
    public void create(String key,byte[] bytes) {
        data.putIfAbsent(key,bytes.clone());
        if (crashAfterUpload.getAndSet(false)) throw new IllegalStateException("Simulated interruption after immutable write");
    }
}
