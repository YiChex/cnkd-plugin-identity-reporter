package cnkd.identity;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.*;

public final class DeliveryReliabilityTest {
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static Payload.Observation sessionEvent(String type, String id, String sid, String quality) {
        Payload.Observation event = new Payload.Observation();
        event.eventType = type;
        event.connectHexId = id;
        event.sessionId = sid;
        event.identityQuality = quality;
        event.name = "same";
        return event;
    }
    private static Payload mixedSessions(Payload p) {
        p.observations.add(sessionEvent("join", "AB", "s1", "weak"));
        p.observations.add(sessionEvent("join", "CD", "s2", "strong"));
        p.observations.add(sessionEvent("leave", "CD", "s2", "strong"));
        p.observations.add(sessionEvent("leave", "AB", "s3", "strong"));
        p.observations.add(sessionEvent("leave", "CD", "s1", "strong"));
        p.observations.add(sessionEvent("join", "AB", "s1", "strong"));
        p.observations.add(sessionEvent("leave", "ab", "s1", "strong"));
        p.observations.add(sessionEvent("leave", "AB", null, "weak"));
        p.observations.add(sessionEvent("leave", "AB", "s4", "strong"));
        p.observations.add(sessionEvent("join", "AB", "s4", "weak"));
        p.observations.add(sessionEvent("leave", "AB", "s4", "invalid"));
        return p;
    }
    private static void sessionQuality(java.nio.file.Path home, PluginConfig config, LogSink log,
            AtomicInteger phase, Set<String> sent) throws Exception {
        LocalBuffer buffer = new LocalBuffer(home,4,log);
        Uploader uploader = new Uploader(config,buffer,log);
        var gson = new com.google.gson.Gson();
        Payload p = mixedSessions(uploader.newPayload());
        String original = gson.toJson(p);
        JsonObject expected = JsonParser.parseString(original).getAsJsonObject();
        expected.getAsJsonArray("observations").get(5).getAsJsonObject().addProperty("identityQuality","weak");
        expected.getAsJsonArray("observations").get(6).getAsJsonObject().addProperty("identityQuality","weak");
        phase.set(1);
        sent.clear();
        require(!uploader.send(p) && buffer.hasPending(), "missing staged pair");
        require(original.equals(gson.toJson(p)), "mutated caller's events");
        require(sent.equals(Set.of(gson.toJson(expected))), "wrong session quality in new batch");
        phase.set(9);
        uploader.replayPending(1);
        require(sent.size()==1 && !buffer.hasPending(), "retry changed session bytes");

        String previous = gson.toJson(mixedSessions(uploader.newPayload()));
        buffer.stage(previous);
        uploader.replayPending(1);
        require(sent.contains(previous) && !buffer.hasPending(), "rewrote historical leave quality");

        Payload many = uploader.newPayload();
        for (int i=0; i<999; i++) many.observations.add(new Payload.Observation());
        many.observations.add(sessionEvent("join","AB","sid","weak"));
        many.observations.add(sessionEvent("leave","AB","sid","strong"));
        sent.clear();
        require(uploader.send(many) && sent.size()==2, "expected split at observation limit");
        for (String raw : sent) {
            var rows = JsonParser.parseString(raw).getAsJsonObject().getAsJsonArray("observations");
            if (rows.size()==1) require("strong".equals(rows.get(0).getAsJsonObject().get("identityQuality").getAsString()),
                "a join in another batch affected leave quality");
        }
    }

    public static void main(String[] args) throws Exception {
        var home = Files.createTempDirectory("reporter-delivery-");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        AtomicInteger phase = new AtomicInteger();
        var sent = Collections.synchronizedSet(new HashSet<String>());
        server.createContext("/batch", exchange -> {
            String raw = new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
            sent.add(raw);
            JsonObject batch = JsonParser.parseString(raw).getAsJsonObject();
            String id = batch.get("batchId").getAsString();
            String result = phase.get()==0 ? "<html>maintenance</html>" :
                "{\"ok\":true,\"data\":{\"status\":\"accepted\",\"received\":1,\"skipped\":0,\"batchId\":\""
                    + (phase.get()==2 ? "mismatch" : id)+"\"}}";
            if (phase.get()==4 || phase.get()==5) {
                String skipped = phase.get()==4 ? "1" : "8";
                result="{\"ok\":true,\"data\":{\"status\":\"partial\",\"received\":1,\"skipped\":1,\"batchId\":\""+id+
                    "\",\"skippedItems\":[{\"stream\":\"observations\",\"index\":"+skipped+"}]}}";
            }
            if (phase.get()==6) result=result.replace("\"accepted\"", "\"accepted\",\"serverKey\":\"wrong\"");
            if (phase.get()==7 || phase.get()==8) {
                int start = phase.get()==7 ? 2 : 1;
                result="{\"ok\":true,\"data\":{\"status\":\"partial\",\"received\":1,\"skipped\":2,\"batchId\":\""+id+
                    "\",\"skippedItems\":[],\"skippedRanges\":[{\"stream\":\"observations\",\"start\":"+start+",\"count\":2}]}}";
            }
            if (phase.get()==9) result=result.replace("\"received\":1", "\"received\":"+batch.getAsJsonArray("observations").size());
            byte[] data = result.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(phase.get()==1 ? 503 : 200,data.length);
            try (var reply = exchange.getResponseBody()) { reply.write(data); }
        });
        server.start();
        try {
            var logs = new AtomicInteger();
            LogSink log = new LogSink() {
                public void info(String m) {}
                public void warn(String m) { logs.incrementAndGet(); }
                public void error(String m) { logs.incrementAndGet(); }
                public void error(String m,Throwable e) { logs.incrementAndGet(); }
            };
            PluginConfig config = new PluginConfig();
            config.endpoint = "http://127.0.0.1:"+server.getAddress().getPort()+"/batch";
            config.serverId = "demo";
            config.token = UUID.randomUUID().toString();
            LocalBuffer buffer = new LocalBuffer(home,1,log);
            Uploader uploader = new Uploader(config,buffer,log);
            Payload payload = uploader.newPayload();
            payload.observations.add(new Payload.Observation());
            require(!uploader.send(payload),"maintenance page accepted");
            phase.set(1);
            for (int i=0;i<25;i++) uploader.replayPending(1);
            require(buffer.pending().size()==1 && logs.get()==0,"outage removed data or spammed logs");
            phase.set(2);
            uploader.replayPending(1);
            require(buffer.pending().size()==1,"wrong batch acknowledged");
            phase.set(3);
            uploader.replayPending(1);
            require(buffer.pending().isEmpty() && sent.size()==1 && uploader.successBatches()==1,"replay mismatch");
            phase.set(6);
            Payload wrong=uploader.newPayload();
            wrong.observations.add(new Payload.Observation());
            require(!uploader.send(wrong) && buffer.pending().size()==1,"wrong server confirmed");
            phase.set(3);
            uploader.replayPending(1);
            require(buffer.pending().isEmpty() && uploader.successBatches()==2,"retry wrong server response");
            Payload pair=uploader.newPayload();
            Payload.Observation first=new Payload.Observation(), second=new Payload.Observation();
            first.name="first"; second.name="second";
            pair.observations.add(first); pair.observations.add(second);
            phase.set(5);
            require(!uploader.send(pair) && buffer.pending().size()==1,"invalid item index lost data");
            phase.set(4);
            uploader.replayPending(1);
            require(buffer.pending().isEmpty() && uploader.successBatches()==2 && uploader.reviewItems()==1,"partial accounted as full");
            Payload direct=uploader.newPayload();
            direct.observations.add(first); direct.observations.add(second);
            require(!uploader.send(direct) && buffer.pending().isEmpty() && uploader.reviewItems()==2,"partial return semantics");
            try (var items=Files.list(home.resolve("buffer/failed"))) {
                for (var path : (Iterable<java.nio.file.Path>)items::iterator) {
                    var records=JsonParser.parseString(Files.readString(path)).getAsJsonObject().getAsJsonArray("observations");
                    require(records.size()==1 && "second".equals(records.get(0).getAsJsonObject().get("name").getAsString()),"wrong item in review");
                    Files.delete(path);
                }
            }
            Payload triple=uploader.newPayload();
            triple.observations.add(first);
            triple.observations.add(second);
            triple.observations.add(second);
            phase.set(7);
            require(!uploader.send(triple) && buffer.pending().size()==1,"bad skipped range released batch");
            phase.set(8);
            uploader.replayPending(1);
            require(buffer.pending().isEmpty() && uploader.reviewItems()==4,"range reconciliation");
            try (var items=Files.list(home.resolve("buffer/failed"))) {
                var file=items.findFirst().orElseThrow();
                var records=JsonParser.parseString(Files.readString(file)).getAsJsonObject().getAsJsonArray("observations");
                require(records.size()==2 && records.get(0).getAsJsonObject().get("name").getAsString().equals("second"),
                    "accepted item stored for review");
                Files.delete(file);
            }
            Files.delete(home.resolve("buffer/failed"));
            phase.set(1);
            var mixed = home.resolve("buffer/buffer-20251201.jsonl");
            String bad = "{broken-source";
            String good = "{\"batchId\":\"legacy-1\",\"observations\":[{}],\"serverId\":\"demo\"}";
            Files.writeString(mixed,bad+"\n"+good+"\n{}\n");
            int before = logs.get();
            for (int i=0;i<4;i++) uploader.replayPending(2);
            require(uploader.malformedLines()==2 && logs.get()==before+1,"malformed line spam");
            require(Files.readAllLines(mixed).size()==1 && Files.readString(mixed).contains("legacy-1"),
                "lost or duplicated good line");
            try (var files=Files.list(home.resolve("buffer/failed"))) {
                var originals = new HashSet<String>();
                for (var file : (Iterable<java.nio.file.Path>)files::iterator)
                    originals.add(JsonParser.parseString(Files.readString(file)).getAsJsonObject().get("raw").getAsString());
                require(originals.equals(Set.of(bad,"{}")),"source lines not recoverable");
            }
            phase.set(3);
            uploader.replayPending(2);
            require(buffer.pending().isEmpty() && uploader.successBatches()==3,"bad line blocked valid sibling");
            var unreadable = home.resolve("buffer/buffer-20251202.jsonl");
            Files.write(unreadable,new byte[]{(byte)0xff});
            before = logs.get();
            for (int i=0;i<4;i++) uploader.replayPending(2);
            require(Files.exists(unreadable) && logs.get()==before+1,"repeated corrupt file notices");
            LocalBuffer limited = new LocalBuffer(home.resolve("limit"),1,log);
            var old = limited.stage("x".repeat(810000));
            require(old!=null && limited.totalBytes()==810001,"failed initial capacity");
            before = logs.get();
            require(limited.stage("y".repeat(270000))==null && limited.stage("z".repeat(270000))==null
                && limited.discardedBatches()==2 && logs.get()==before+1 && Files.exists(old),"capacity discarded prior data");
            limited.keep(old,List.of("short"));
            var next = limited.stage("w".repeat(920000));
            require(next!=null,"shrinking old files did not release quota");
            limited.remove(next);
            limited.review("r".repeat(700000),"review-limit");
            require(limited.stage("s".repeat(390000))==null,"review does not count against quota");
            var reopened = new LocalBuffer(home.resolve("limit"),1,log);
            require(reopened.stage("s".repeat(390000))==null && reopened.stage("a".repeat(200000))!=null,
                "capacity incorrect after restart");
            EventQueue queue = new EventQueue(128);
            queue.offer(new Payload.Observation());
            var result = new AtomicReference<EventQueue.Batch>();
            Thread worker = new Thread(()->{
                try { result.set(queue.poll(100,30000,30000)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            });
            worker.start();
            long until = System.nanoTime()+2_000_000_000L;
            while (queue.observationDepth()>0 && System.nanoTime()<until) Thread.yield();
            worker.interrupt();
            worker.join(2000);
            require(result.get()!=null && result.get().size()==1,"lost drained event on interrupt");
            require(Reporter.idleWaitMs(0,false,50)==300000L,"unnecessary idle polling");
            require(Reporter.idleWaitMs(1,true,5000)==5000L,"pending replay waits for player activity");
            require(Reporter.idleWaitMs(30,true,60000)==10000L,"maintenance delayed");
            require(Reporter.idleWaitMs(0,true,-100)==1L,"past deadline busy loop");
            // An empty room with an existing file must resume without a fresh game event.
            phase.set(3);
            PluginConfig idle = new PluginConfig();
            idle.endpoint=config.endpoint;
            idle.serverId=config.serverId;
            idle.token=config.token;
            idle.autoRegister=false;
            idle.banSyncEnabled=false;
            idle.flushIntervalSeconds=5;
            var idleHome=home.resolve("idle");
            LocalBuffer waiting = new LocalBuffer(idleHome,1,log);
            Payload stalled=new Uploader(idle,waiting,log).newPayload();
            stalled.observations.add(new Payload.Observation());
            waiting.append(stalled);
            require(waiting.hasPending(),"fixture");
            int beforeIdle=sent.size();
            long started=System.nanoTime();
            try(Reporter reporter=new Reporter(idle,idleHome,log)){
                reporter.start();
                while(waiting.hasPending()&&System.nanoTime()-started<12_000_000_000L) Thread.sleep(40);
                require(!waiting.hasPending(),"empty room ignored pending replay");
                require(System.nanoTime()-started>=4_900_000_000L,"replay interval ignored");
                require(sent.size()==beforeIdle+1,"unexpected data in idle replay");
            }
            sessionQuality(home.resolve("quality"),config,log,phase,sent);
            System.out.println("PASS same-batch session quality, split boundaries and replay");
            System.out.println("PASS delivery outage, replay identity, confirmation, idle replay and shutdown handoff");
        } finally {
            server.stop(0);
            try (var files=Files.walk(home)) {
                for (var path : (Iterable<java.nio.file.Path>)files.sorted(Comparator.reverseOrder())::iterator)
                    Files.deleteIfExists(path);
            }
        }
    }
}
