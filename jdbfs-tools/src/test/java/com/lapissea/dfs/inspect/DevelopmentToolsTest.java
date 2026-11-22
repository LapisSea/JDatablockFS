package com.lapissea.dfs.inspect;

import com.lapissea.dfs.inspect.display.imgui.components.FrameNavigation;
import com.lapissea.dfs.inspect.logging.LoggedMemoryUtils;
import com.lapissea.dfs.inspect.logging.MemoryLogConfig;
import com.lapissea.dfs.io.impl.MemoryData;
import org.testng.annotations.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.LongStream;

import static org.testng.Assert.*;

public class DevelopmentToolsTest{
	private static void await(BooleanSupplier ready) throws Exception{
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
		while(!ready.getAsBoolean()){
			if(System.nanoTime()>deadline) fail("Timed out waiting for development tools");
			Thread.sleep(10);
		}
	}
	@Test
	public void navigationRetainsEachSessionAndDisablesFollowWhenSteppingBack(){
		var navigation = new FrameNavigation();
		var first      = navigation.session("first");
		first.clamp(10);
		assertEquals(first.frame, 10);
		first.step(-1, 10);
		first.clamp(11);
		assertFalse(first.follow);
		assertEquals(first.frame, 9);
		var second = navigation.session("second");
		second.clamp(3);
		assertEquals(second.frame, 3);
		assertSame(navigation.session("first"), first);
		first.start = 2;
		first.end = 6;
		first.clamp(11);
		assertEquals(first.frame, 6);
		assertEquals(FrameNavigation.scrub(0.5F, 2, 6), 4);
		assertEquals(FrameNavigation.scrub(-1, 2, 6), 2);
		first.clamp(0);
		assertEquals(first.frame, 0);
		first.clamp(1);
		assertEquals(first.frame, 1);
		assertEquals(first.start, 1);
		assertEquals(first.end, 1);
		navigation.delete("first");
		assertNotSame(navigation.session("first"), first);
	}
	@Test
	public void localHistoryReopensSessionsAndIndexesStoredSequence() throws Exception{
		try(var local = new LocalLogConnection(false)){
			var session = local.openSession("local");
			session.getIOHook().writeEvent(MemoryData.viewOf(new byte[]{1}), LongStream.of(0));
			session.getIOHook().writeEvent(MemoryData.viewOf(new byte[]{2}), LongStream.of(0));
			assertEquals(local.view.getSession("local").orElseThrow().frameCount(), 2);
			assertEquals(session.readFrame(1), new byte[]{1});
			session.close();
			var reopened = local.openSession("local");
			reopened.getIOHook().writeEvent(MemoryData.viewOf(new byte[]{3}), LongStream.empty());
			assertEquals(reopened.readStats().frameCount(), 1L);
			local.view.deleteSession("local");
			assertTrue(local.view.getSessionNames().isEmpty());
		}
		var db = new FrameDB(MemoryData.empty());
		db.store("sparse", new IPC.FullFrame(42, new byte[]{42}, IPC.RangeSet.EMPTY, ""));
		assertEquals(db.resolveIndex("sparse", 1).uid(), 42L);
		assertNull(db.resolveIndex("sparse", 0));
	}
	@Test(timeOut = 12000)
	public void localSynchronousWritesWaitForPresentationAndReleaseOnClose() throws Exception{
		try(var local = new LocalLogConnection(true)){
			var session = local.openSession("sync");
			var written = CompletableFuture.runAsync(() -> {
				try{ session.getIOHook().writeEvent(MemoryData.viewOf(new byte[]{1}), LongStream.empty()); }catch(Exception e){
					throw new RuntimeException(e);
				}
			}, Thread.ofVirtual()::start);
			await(() -> local.view.getSession("sync").orElseThrow().frameCount() == 1);
			assertFalse(written.isDone());
			local.view.getSession("sync").orElseThrow().getFrameData(1).framePresented();
			written.get(5, TimeUnit.SECONDS);
			var second = CompletableFuture.runAsync(() -> {
				try{ session.getIOHook().writeEvent(MemoryData.viewOf(new byte[]{2}), LongStream.empty()); }catch(Exception e){
					throw new RuntimeException(e);
				}
			}, Thread.ofVirtual()::start);
			await(() -> local.view.getSession("sync").orElseThrow().frameCount() == 2);
			local.close();
			second.get(5, TimeUnit.SECONDS);
		}
	}
	@Test(timeOut = 12000)
	public void stalePresentationCannotReleaseAFrameAfterClear() throws Exception{
		try(var local = new LocalLogConnection(true)){
			var session = local.openSession("clear");
			var first = CompletableFuture.runAsync(() -> {
				try{ session.logSnapshot(DBLogConnection.Snapshot.capture(MemoryData.viewOf(new byte[]{1}), LongStream.empty())); }catch(Exception e){
					throw new RuntimeException(e);
				}
			}, Thread.ofVirtual()::start);
			await(() -> local.view.getAnySession().orElseThrow().frameCount() == 1);
			var stale = local.view.getAnySession().orElseThrow().getFrameData(1);
			session.clear();
			first.get(5, TimeUnit.SECONDS);
			var next = CompletableFuture.runAsync(() -> {
				try{ session.logSnapshot(DBLogConnection.Snapshot.capture(MemoryData.viewOf(new byte[]{2}), LongStream.empty())); }catch(Exception e){
					throw new RuntimeException(e);
				}
			}, Thread.ofVirtual()::start);
			await(() -> local.view.getAnySession().orElseThrow().frameCount() == 1);
			stale.framePresented();
			assertFalse(next.isDone());
			local.view.getAnySession().orElseThrow().getFrameData(1).framePresented();
			next.get(5, TimeUnit.SECONDS);
		}
	}
	@Test(timeOut = 20000, invocationCount = 3)
	public void configuredServerCaptureDeletionAndReopening() throws Exception{
		var server  = new DBLogIngestServer(() -> new FrameDB(MemoryData.empty()), 0);
		var running = CompletableFuture.runAsync(() -> {
			try{ server.start(); }catch(Exception e){ throw new RuntimeException(e); }
		}, Thread.ofVirtual()::start);
		int port    = server.listeningPort().get(5, TimeUnit.SECONDS);
		try(var remote = new DBLogConnection.OfRemote(new InetSocketAddress(InetAddress.getLoopbackAddress(), port))){
			var session = remote.openSession("delete");
			session.getIOHook().writeEvent(MemoryData.viewOf(new byte[]{1}), LongStream.of(0));
			assertEquals(session.readStats().frameCount(), 1L);
			session.delete();
			assertFalse(server.view.getSessionNames().contains("delete"));
			var reopened = remote.openSession("delete");
			reopened.getIOHook().writeEvent(MemoryData.viewOf(new byte[]{2}), LongStream.of(0));
			assertEquals(reopened.readLastFrame(), new byte[]{2});
			server.view.deleteSession("delete");
			assertFalse(server.view.getSessionNames().contains("delete"));
		}finally{
			server.stop();
			running.get(5, TimeUnit.SECONDS);
		}
	}
	/// Stores are batched, a batch queued before a clear must not take frames sent after it, the clear would delete them.
	@Test
	public void framesSentAfterAClearSurviveIt() throws Exception{
		var server  = new DBLogIngestServer(() -> new FrameDB(MemoryData.empty()), 0);
		var running = CompletableFuture.runAsync(() -> {
			try{ server.start(); }catch(Exception e){ throw new RuntimeException(e); }
		}, Thread.ofVirtual()::start);
		int port    = server.listeningPort().get(5, TimeUnit.SECONDS);
		try(var remote = new DBLogConnection.OfRemote(new InetSocketAddress(InetAddress.getLoopbackAddress(), port))){
			var session = remote.openSession("clear-order");
			for(int i = 0; i<20; i++){
				session.getIOHook().writeEvent(MemoryData.viewOf(new byte[]{1, (byte)i}), LongStream.of(0));
				session.clear();
				session.getIOHook().writeEvent(MemoryData.viewOf(new byte[]{2, (byte)i}), LongStream.of(0));
				assertEquals(session.readStats().frameCount(), 1L, "Round " + i);
				assertEquals(session.readLastFrame(), new byte[]{2, (byte)i}, "Round " + i);
				session.clear();
			}
		}finally{
			server.stop();
			running.get(5, TimeUnit.SECONDS);
		}
	}
	@Test
	public void asyncOutputCapturesTheCallersTraceAndDrainsBeforeControls() throws Exception{
		try(var local = new LocalLogConnection(false); var async = new AsyncLogConnection(local)){
			var session = async.openSession("async");
			var source  = MemoryData.of(new byte[]{1});
			session.getIOHook().writeEvent(source, LongStream.empty());
			try(var io = source.io()){ io.writeInt1(2); }
			session.getIOHook().writeEvent(source, LongStream.empty());
			assertEquals(session.readStats().frameCount(), 2L);
			assertEquals(session.readFrame(1), new byte[]{1}, "Snapshot copied before asynchronous output");
			assertTrue(local.view.getAnySession().orElseThrow().getFrameData(1).stacktrace().contains("asyncOutputCapturesTheCallersTrace"));
			session.clear();
			session.getIOHook().writeEvent(source, LongStream.empty());
			assertEquals(session.readStats().frameCount(), 1L);
			session.delete();
			assertTrue(local.view.getSessionNames().isEmpty());
		}
	}
	@Test
	public void disabledAndFailedServerFallbackDoNotOpenDisplays() throws Exception{
		assertSame(LoggedMemoryUtils.createConnection(new MemoryLogConfig(Map.of())), DBLogConnection.Blank.INSTANCE);
		int port;
		try(var socket = new ServerSocket(0)){ port = socket.getLocalPort(); }
		assertSame(LoggedMemoryUtils.createConnection(new MemoryLogConfig(Map.of("port", port, "loggerType", "SERVER", "loggerFallback", "NONE"))), DBLogConnection.Blank.INSTANCE);
	}
	@Test(timeOut = 15000)
	public void fileWatchTracksReplacementDeletionAndRecreation() throws Exception{
		var dir  = Files.createTempDirectory("database-watch-test-");
		var path = dir.resolve("database.db");
		Files.write(path, new byte[]{1});
		try(var watcher = new FileWatch(path)){
			var view = watcher.view();
			await(() -> view.getAnySession().orElseThrow().frameCount() == 1);
			var session     = view.getAnySession().orElseThrow();
			var replacement = dir.resolve("replacement.db");
			Files.write(replacement, new byte[]{2, 3});
			Files.move(replacement, path, StandardCopyOption.REPLACE_EXISTING);
			await(() -> session.frameCount() == 2);
			assertEquals(session.getFrameData(2).contents().readAll(), new byte[]{2, 3});
			Files.delete(path);
			await(() -> session.frameCount() == 1 && readSize(session) == 0);
			Files.write(path, new byte[]{4});
			await(() -> session.frameCount() == 2);
			assertEquals(session.getFrameData(2).contents().readAll(), new byte[]{4});
		}finally{
			Files.deleteIfExists(path);
			Files.deleteIfExists(dir);
		}
	}
	private static long readSize(SessionSetView.SessionView session){
		                                                                try{
			                                                                return session.getFrameData(session.frameCount()).contents().getIOSize();
		                                                                }catch(Exception e){ throw new RuntimeException(e); }
	                                                                }
}
