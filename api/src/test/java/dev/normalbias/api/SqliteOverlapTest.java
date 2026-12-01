package dev.normalbias.api;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class SqliteOverlapTest {
    @TempDir Path root;
    byte[] tone() throws IOException { try(var input=getClass().getResourceAsStream("/tone.mp3")) { return input.readAllBytes(); } }
    final class Instance implements AutoCloseable {
        final StorageDirectory directory;
        final SqliteDataSource source;
        final JdbcTemplate db;
        final StorageOperations operations;
        final TrackStore tracks;
        final AuthService auth;
        final TransactionTemplate tx;
        Instance(Path path) throws Exception {
            directory=new StorageDirectory(path,true);
            source=new SqliteDataSource("jdbc:sqlite:"+path.resolve("catalogue.sqlite"));
            try(var lock=directory.coordinate()) { SchemaMigrations.migrate(Flyway.configure().dataSource(source).locations("classpath:db/sqlite").load()); }
            db=new JdbcTemplate(source);
            var manager=new DataSourceTransactionManager(source); tx=new TransactionTemplate(manager);
            operations=new StorageOperations(db,manager,directory); tracks=new TrackStore(db,operations,268435456);
            auth=new AuthService(db,Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8(),Clock.systemUTC(),manager);
        }
        Track upload() throws IOException { byte[] bytes=tone();return tracks.upload(new ByteArrayInputStream(bytes),"synthetic.mp3",bytes.length).track(); }
        public void close() throws Exception { directory.close(); }
    }
    @Test void overlappingStartupPreservesActiveUploadAndSharesAuthGrantsAndRevocation() throws Exception {
        try(var old=new Instance(root); var pool=Executors.newFixedThreadPool(2)) {
            old.auth.bootstrap("owner",AuthServiceTest.PASSWORD);
            var issued=old.auth.login("owner",AuthServiceTest.PASSWORD,"BEARER","loopback");
            var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
            byte[] bytes=tone();
            var body=new ByteArrayInputStream(bytes) {
                boolean first=true;
                @Override public int read(byte[] b,int off,int len) {
                    if(first) { first=false; entered.countDown();try { if(!release.await(10,TimeUnit.SECONDS))throw new AssertionError("upload timeout"); }catch(InterruptedException e){throw new IllegalStateException(e);} }
                    return super.read(b,off,len);
                }
            };
            var upload=pool.submit(()->old.tracks.upload(body,"synthetic.mp3",bytes.length));
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            try(var replacement=new Instance(root)) {
                assertTrue(replacement.auth.authenticate(issued.token(),"BEARER").isPresent());
                var observer=new Recording();new StorageInspector(replacement.db,replacement.tracks,replacement.directory).inspect(false,observer);
                assertTrue(observer.findings.isEmpty(),observer.findings.toString());
                release.countDown();assertTrue(upload.get(5,TimeUnit.SECONDS).created());
                Track track=replacement.tracks.list(0,50,"").items().getFirst();
                var grant=old.auth.grant(issued.identity(),track.id());
                String token=grant.href().split("grant=")[1];
                assertTrue(replacement.auth.authenticateGrant(token,track.id()).isPresent());
                old.auth.logout(issued.identity());
                assertTrue(replacement.auth.authenticateGrant(token,track.id()).isEmpty());
                assertTrue(replacement.auth.authenticate(issued.token(),"BEARER").isEmpty());
                replacement.tracks.delete(track.id());
                var a=pool.submit(()->old.tracks.upload(new ByteArrayInputStream(bytes),"a.mp3",bytes.length));
                var b=pool.submit(()->replacement.tracks.upload(new ByteArrayInputStream(bytes),"b.mp3",bytes.length));
                assertNotEquals(a.get(5,TimeUnit.SECONDS).created(),b.get(5,TimeUnit.SECONDS).created());
                assertEquals(1,replacement.tracks.list(0,50,"").total());
                // A descriptor opened before a peer deletion can finish draining.
                try(var audio=old.tracks.openAudio(track.id())) {
                    replacement.tracks.delete(track.id());
                    byte[] drained=new byte[bytes.length];audio.file().readFully(drained);assertArrayEquals(bytes,drained);
                }
            } finally { release.countDown(); }
        }
    }
    @Test void sharedInspectionLeaseResultsAndCrossInstanceMutationRevalidation() throws Exception {
        try(var old=new Instance(root);var replacement=new Instance(root)) {
            Track track=old.upload();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
            var inspector=new StorageInspector(old.db,old.tracks,old.directory) {
                @Override String hash(InputStream input) throws IOException {
                    entered.countDown();try { if(!release.await(5,TimeUnit.SECONDS))throw new IOException("hash timeout"); }catch(InterruptedException e){throw new IOException(e);}
                    return super.hash(input);
                }
            };
            var owner=new InspectionService(inspector);var peer=new InspectionService(new StorageInspector(replacement.db,replacement.tracks,replacement.directory));
            try {
                var run=owner.start("full");assertTrue(entered.await(5,TimeUnit.SECONDS));
                assertEquals(run.id(),peer.active().orElseThrow().id());
                assertThrows(org.springframework.web.server.ResponseStatusException.class,()->peer.start("quick"));
                replacement.tracks.delete(track.id());replacement.upload();release.countDown();
                var status=await(peer,run.id());assertEquals("COMPLETED",status.state());assertEquals(1,status.skippedChangedTracks());
                owner.close();assertEquals(status,peer.status(run.id()));assertEquals(0,peer.findings(run.id(),0,50).total());
            } finally { release.countDown();owner.close();peer.close(); }
        }
    }
    @Test void artworkJobCanBePreviewedAndAcceptedByAnotherInstance() throws Exception {
        try(var old=new Instance(root);var replacement=new Instance(root)) {
            Track track=old.upload();old.tracks.edit(track.id(),new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("artist","Artist").put("album","Album"));
            var png=new ByteArrayOutputStream();javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(16,16,1),"png",png);
            String release="11111111-1111-1111-1111-111111111111";
            AlbumProvider provider=new AlbumProvider() {
                public List<Candidate> search(String artist,String album){return List.of(new Candidate(release,"Album","Artist","","","",1,"group","https://musicbrainz.org/release/"+release));}
                public byte[] cover(String id){return png.toByteArray();}
            };
            var a=new AlbumArtwork(old.tracks,old.db,old.tx,provider,old.directory);
            var b=new AlbumArtwork(replacement.tracks,replacement.db,replacement.tx,provider,replacement.directory);
            try {
                var job=a.start(new AlbumArtwork.Start(List.of(track.id())));
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                while(b.status(job.id()).state().equals("LOOKING_UP")&&System.nanoTime()<deadline)Thread.sleep(10);
                assertEquals("READY",b.status(job.id()).state());assertEquals(1,b.candidates(job.id(),0,10).total());
                assertArrayEquals(png.toByteArray(),b.preview(job.id(),release));
                a.accept(job.id(),new AlbumArtwork.Accept(release,job.revision()));
                assertArrayEquals(png.toByteArray(),b.get(track.id()));assertEquals(1,b.artworkVersion());
                assertThrows(org.springframework.web.server.ResponseStatusException.class,()->b.accept(job.id(),new AlbumArtwork.Accept(release,job.revision())));
            } finally {a.stop();b.stop();}
        }
    }
    @Test void backgroundProviderWorkIsClaimedOnceWithoutBlockingPeerStartup() throws Exception {
        try(var old=new Instance(root);var replacement=new Instance(root);var pool=Executors.newSingleThreadExecutor()) {
            Track track=old.upload();old.tracks.edit(track.id(),new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("artist","Artist").put("album","Album"));
            var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var calls=new java.util.concurrent.atomic.AtomicInteger();
            AlbumProvider provider=new AlbumProvider() {
                public List<Candidate> search(String artist,String album) throws InterruptedException {
                    calls.incrementAndGet();entered.countDown();if(!release.await(5,TimeUnit.SECONDS))throw new IllegalStateException("provider timeout");return List.of();
                }
                public byte[] cover(String id){throw new AssertionError("No candidate");}
            };
            var a=new AlbumArtwork(old.tracks,old.db,old.tx,provider,old.directory);
            var b=new AlbumArtwork(replacement.tracks,replacement.db,replacement.tx,provider,replacement.directory);
            try {
                var first=new BackgroundArtwork(old.db,old.tracks,new EmbeddedArtwork(old.tracks),a);
                var second=new BackgroundArtwork(replacement.db,replacement.tracks,new EmbeddedArtwork(replacement.tracks),b);
                var work=pool.submit(first::runPending);assertTrue(entered.await(5,TimeUnit.SECONDS));
                second.runPending();assertEquals(1,calls.get());
                try(var starting=new Instance(root)){assertEquals(1,starting.tracks.list(0,50,"").total());}
                release.countDown();work.get(5,TimeUnit.SECONDS);second.runPending();assertEquals(1,calls.get());
            } finally {release.countDown();a.stop();b.stop();}
        }
    }
    static InspectionService.Status await(InspectionService service,UUID id) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(System.nanoTime()<deadline){var status=service.status(id);if(!status.state().equals("RUNNING"))return status;Thread.sleep(10);}
        throw new AssertionError("inspection timeout");
    }
    static final class Recording implements StorageInspector.Observer {
        final List<StorageInspector.Finding> findings=new ArrayList<>();
        public void snapshot(long n){}public void visited(boolean c){}public void finding(StorageInspector.Finding f){findings.add(f);}
    }
}
