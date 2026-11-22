package com.lapissea.dfs.inspect;

import com.lapissea.dfs.inspect.display.imgui.components.SettingsUIComponent;
import com.lapissea.dfs.inspect.frame.FrameUtils;
import com.lapissea.dfs.io.impl.MemoryData;
import org.testng.annotations.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

public class FrameTimingTest{
	@Test
	public void wireFramesPreserveNanosecondsAndStreamBoundaries() throws Exception{
		var full = new IPC.FullFrame(1, new byte[]{1, 2}, IPC.RangeSet.EMPTY, "full", -1);
		var diff = new IPC.DiffFrame(2, 1, -1, new FrameUtils.DiffBlock[]{new FrameUtils.DiffBlock(1, new byte[]{3})},
		                             new IPC.RangeSet(new long[]{1, 1}), "diff", 1234567890123L);
		var bytes = new ByteArrayOutputStream();
		var out   = new DataOutputStream(bytes);
		IPC.writeFullFrame(out, full);
		IPC.writeDiffFrame(out, diff);
		IPC.writeFullFrame(out, new IPC.FullFrame(3, new byte[]{4}, IPC.RangeSet.EMPTY, "zero", 0));
		var in          = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
		var decodedFull = IPC.readFullFrame(in);
		var decodedDiff = IPC.readDiffFrame(in);
		assertEquals(decodedFull.writeIntervalNanos(), -1L);
		assertEquals(decodedFull.data(), full.data());
		assertEquals(decodedDiff.writeIntervalNanos(), diff.writeIntervalNanos());
		assertEquals(decodedDiff.parts()[0].data(), diff.parts()[0].data());
		assertEquals(decodedDiff.stacktrace(), "diff");
		assertEquals(IPC.readFullFrame(in).writeIntervalNanos(), 0L);
		assertEquals(in.available(), 0);
	}
	
	@Test
	public void timingSurvivesStorageReopenAndLongDiffChainSquashing() throws Exception{
		var storage = MemoryData.empty();
		var db      = new FrameDB(storage);
		db.store("timing", new IPC.FullFrame(1, new byte[]{1}, IPC.RangeSet.EMPTY, "first", -1));
		for(int i = 2; i<=70; i++){
			db.store("timing", new IPC.DiffFrame(i, i - 1, -1,
			                                     new FrameUtils.DiffBlock[]{new FrameUtils.DiffBlock(0, new byte[]{(byte)i})},
			                                     IPC.RangeSet.EMPTY, "frame " + i, i*1000000001L));
		}
		var reopened = FrameDependenciesTest.reopen(db, storage);
		assertEquals(reopened.resolve("timing", 1).writeIntervalNanos(), -1L);
		for(int i = 2; i<=70; i++){
			var frame = reopened.resolve("timing", i);
			assertEquals(frame.writeIntervalNanos(), i*1000000001L, "Timing of frame " + i);
			assertEquals(frame.stacktrace(), "frame " + i);
			assertEquals(frame.data(), new byte[]{(byte)i});
		}
	}
	
	@Test(timeOut = 15000)
	public void loggingClientCapturesIntervalsAndResetsAfterClear() throws Exception{
		try(var handshake = new ServerSocket(0);
		    var management = new ServerSocket(0);
		    var session = new ServerSocket(0)){
			handshake.setSoTimeout(5000);
			management.setSoTimeout(5000);
			session.setSoTimeout(5000);
			var received = CompletableFuture.supplyAsync(() -> {
				try{
					try(var socket = handshake.accept()){
						socket.setSoTimeout(5000);
						var in  = new DataInputStream(socket.getInputStream());
						var out = new DataOutputStream(socket.getOutputStream());
						assertEquals(IPC.readEnum(in, IPC.MSGConnection.class), IPC.MSGConnection.CONNECT);
						IPC.writeEnum(out, IPC.MSGConnection.ACK, false);
						IPC.writePortNum(out, management.getLocalPort(), true);
					}
					try(var socket = management.accept()){
						socket.setSoTimeout(5000);
						var in  = new DataInputStream(socket.getInputStream());
						var out = new DataOutputStream(socket.getOutputStream());
						assertEquals(IPC.readEnum(in, IPC.MSGConnection.class), IPC.MSGConnection.REQUEST_SESSION);
						assertEquals(IPC.readString(in), "timing");
						IPC.writeEnum(out, IPC.MSGConnection.ACK, false);
						IPC.writePortNum(out, session.getLocalPort(), true);
						try(var frames = session.accept()){
							frames.setSoTimeout(5000);
							var frameIn  = new DataInputStream(frames.getInputStream());
							var frameOut = new DataOutputStream(frames.getOutputStream());
							assertEquals(IPC.readEnum(frameIn, IPC.MSGSession.class), IPC.MSGSession.CLEAR);
							IPC.writeEnum(frameOut, IPC.MSGSession.ACK, true);
							assertEquals(IPC.readEnum(frameIn, IPC.MSGSession.class), IPC.MSGSession.FRAME_FULL);
							var first = IPC.readFullFrame(frameIn);
							IPC.writeEnum(frameOut, IPC.MSGSession.ACK, true);
							assertEquals(IPC.readEnum(frameIn, IPC.MSGSession.class), IPC.MSGSession.FRAME_DIFF);
							var second = IPC.readDiffFrame(frameIn);
							IPC.writeEnum(frameOut, IPC.MSGSession.ACK, true);
							assertEquals(IPC.readEnum(frameIn, IPC.MSGSession.class), IPC.MSGSession.FRAME_FULL);
							var dense = IPC.readFullFrame(frameIn);
							assertEquals(dense.data().length, 1024);
							assertEquals(dense.data()[100], (byte)9);
							IPC.writeEnum(frameOut, IPC.MSGSession.ACK, true);
							assertEquals(IPC.readEnum(frameIn, IPC.MSGSession.class), IPC.MSGSession.CLEAR);
							IPC.writeEnum(frameOut, IPC.MSGSession.ACK, true);
							assertEquals(IPC.readEnum(frameIn, IPC.MSGSession.class), IPC.MSGSession.FRAME_FULL);
							var reset = IPC.readFullFrame(frameIn);
							IPC.writeEnum(frameOut, IPC.MSGSession.ACK, true);
							assertEquals(IPC.readEnum(frameIn, IPC.MSGSession.class), IPC.MSGSession.END);
							assertEquals(IPC.readEnum(in, IPC.MSGConnection.class), IPC.MSGConnection.END);
							return new IPC.SendFrame[]{first, second, reset};
						}
					}
				}catch(Exception e){ throw new CompletionException(e); }
			}, Thread.ofVirtual()::start);
			try(var remote = new DBLogConnection.OfRemote(new InetSocketAddress(InetAddress.getLoopbackAddress(), handshake.getLocalPort()));
			    var log = remote.openSession("timing")){
				var sparse = new byte[1024];
				log.getIOHook().writeEvent(MemoryData.viewOf(sparse), LongStream.of(0));
				sparse[0] = 2;
				log.getIOHook().writeEvent(MemoryData.viewOf(sparse), LongStream.of(0));
				Arrays.fill(sparse, (byte)9);
				log.getIOHook().writeEvent(MemoryData.viewOf(sparse), LongStream.empty());
				log.clear();
				log.getIOHook().writeEvent(MemoryData.viewOf(new byte[]{3}), LongStream.of(0));
			}
			var frames = received.get(5, TimeUnit.SECONDS);
			assertEquals(frames[0].writeIntervalNanos(), -1L);
			assertTrue(frames[1].writeIntervalNanos()>0);
			assertEquals(frames[2].writeIntervalNanos(), -1L);
			assertEquals(frames[2].uid(), 1L);
		}
	}
	
	@Test
	public void timingLabelsDistinguishMissingZeroAndUnits(){
		assertTrue(SettingsUIComponent.formatWriteInterval(-1).startsWith("unavailable"));
		assertEquals(SettingsUIComponent.formatWriteInterval(0), "0 ns");
		assertEquals(SettingsUIComponent.formatWriteInterval(999), "999 ns");
		assertEquals(SettingsUIComponent.formatWriteInterval(1500), "1.500 µs");
		assertEquals(SettingsUIComponent.formatWriteInterval(2500000), "2.500 ms");
		assertEquals(SettingsUIComponent.formatWriteInterval(3750000000L), "3.750 s");
	}
}
