package ru.rpmarchive.sync;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import net.fabricmc.loader.api.FabricLoader;

/** Local observations don't depend on a potentially outdated model index.
 * Publication eligibility is checked against the live, server-owned index. */
final class CatalogModels {
    static final String MAGIC = "RPM-ARCHIVE-MODELS/1";
    static final int MAX_BYTES = 2_000_000;
    private static final URI INDEX = URI.create("https://smi-pearl.vercel.app/api/catalog?models=1");
    private static final Pattern MATERIAL = Pattern.compile("[a-z0-9_]{1,64}");
    private static final long NORMAL_REFRESH = 300_000L, MISS_REFRESH = 60_000L;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "RPM model index"); t.setDaemon(true); return t;
    });
    private static volatile Set<String> models = Set.of();
    private static boolean running, cacheLoaded;
    private static long lastAttempt = Long.MIN_VALUE, lastSuccess = Long.MIN_VALUE;

    static boolean contains(String material, int cmd) {
        if (material == null || cmd < 0 || !MATERIAL.matcher(material).matches()) return false;
        requestRefresh(!models.contains(material + ":" + cmd));
        return true;
    }

    static boolean indexed(Finding row) {
        ArchiveItem item = row.item();
        String key = item.material() + ":" + item.customModelData();
        boolean present = models.contains(key);
        requestRefresh(!present);
        return present;
    }

    private static synchronized void requestRefresh(boolean miss) {
        long now = System.nanoTime() / 1_000_000L;
        if (running) return;
        if (lastAttempt != Long.MIN_VALUE && now-lastAttempt < MISS_REFRESH) return;
        if (!miss && lastSuccess != Long.MIN_VALUE && now-lastSuccess < NORMAL_REFRESH) return;
        running = true;
        lastAttempt = now;
        WORKER.execute(CatalogModels::refresh);
    }

    static Set<String> parseIndex(byte[] bytes) throws IOException {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) throw new IOException("Invalid model index size");
        String text = new String(bytes, StandardCharsets.UTF_8);
        String[] lines = text.split("\\R", -1);
        if (lines.length < 3 || !MAGIC.equals(lines[0])) throw new IOException("Invalid model index header");
        Set<String> out = new HashSet<>();
        for (int i=1; i<lines.length; i++) {
            String line=lines[i];
            if (i==lines.length-1 && line.isEmpty()) continue;
            int sep=line.indexOf(':');
            if (sep<=0 || !MATERIAL.matcher(line.substring(0,sep)).matches()) throw new IOException("Invalid model key");
            String number=line.substring(sep+1);
            try {
                int cmd=Integer.parseInt(number);
                if(cmd<0 || !Integer.toString(cmd).equals(number) || !out.add(line)) throw new IOException("Invalid model key");
            } catch(NumberFormatException e){ throw new IOException("Invalid model number",e); }
            if(out.size()>100_000) throw new IOException("Too many models");
        }
        if(out.isEmpty()) throw new IOException("Empty model index");
        return Set.copyOf(out);
    }

    private static Path cachePath() {
        return FabricLoader.getInstance().getGameDir().resolve("rpm-archive-sync").resolve("model-index-v1.txt");
    }
    private static byte[] bounded(InputStream in) throws IOException {
        byte[] bytes=in.readNBytes(MAX_BYTES+1);
        if(bytes.length>MAX_BYTES)throw new IOException("Model index exceeds size limit");
        return bytes;
    }
    private static void refresh() {
        try {
            Path cache=cachePath();
            if (!cacheLoaded) {
                cacheLoaded=true;
                try (InputStream in=Files.newInputStream(cache)){models=parseIndex(bounded(in));}
                catch (IOException | RuntimeException ignored) {}
            }
            HttpURLConnection connection=(HttpURLConnection)INDEX.toURL().openConnection();
            connection.setConnectTimeout(5_000);connection.setReadTimeout(7_000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept","text/plain");
            try {
                if (connection.getResponseCode()!=200) throw new IOException("HTTP "+connection.getResponseCode());
                byte[] bytes;
                try (InputStream in=connection.getInputStream()){bytes=bounded(in);}
                Set<String> next=parseIndex(bytes);
                models=next;
                synchronized(CatalogModels.class){lastSuccess=System.nanoTime()/1_000_000L;}
                try {
                    Files.createDirectories(cache.getParent());
                    Path temp=Files.createTempFile(cache.getParent(),"model-index-",".tmp");
                    try {
                        Files.write(temp,bytes);
                        try{Files.move(temp,cache,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}
                        catch(AtomicMoveNotSupportedException e){Files.move(temp,cache,StandardCopyOption.REPLACE_EXISTING);}
                    } finally {Files.deleteIfExists(temp);}
                } catch(IOException | RuntimeException ignored) {}
            } finally {connection.disconnect();}
        } catch(IOException | RuntimeException ex) {
            System.getLogger("RPM Archive Sync").log(System.Logger.Level.WARNING,"Model index unavailable; keeping cached index: "+ex.getClass().getSimpleName());
        } finally {synchronized(CatalogModels.class){running=false;}}
    }
}
