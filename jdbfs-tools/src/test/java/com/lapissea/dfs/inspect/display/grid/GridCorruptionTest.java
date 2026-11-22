package com.lapissea.dfs.inspect.display.grid;

import com.lapissea.dfs.MagicID;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.core.DataProvider;
import com.lapissea.dfs.core.chunk.FreeChunk;
import com.lapissea.dfs.inspect.IPC;
import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.primitives.Path;
import com.lapissea.dfs.inspect.display.renderers.MultiRendererBuffer;
import com.lapissea.dfs.inspect.display.renderers.PrimitiveBuffer;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.objects.collections.IOMap;
import com.lapissea.dfs.tools.DrawFont;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.WordSpace;
import com.lapissea.dfs.type.field.annotations.IOValue;
import com.lapissea.dfs.type.field.fields.reflection.BitFieldMerger;
import com.lapissea.dfs.utils.RawRandom;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.stream.StreamSupport;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

public class GridCorruptionTest{
	@IOValue
	public static class Pair extends IOInstance.Managed<Pair>{
		public int first  = 111;
		public int second = 222;
		public Pair(){ }
	}
	
	public enum Mode{A, B, C}
	
	@IOValue
	public static class FixedSiblings extends IOInstance.Managed<FixedSiblings>{
		public Mode mode = Mode.A;
		public int  last = 333;
		public FixedSiblings(){ }
	}
	
	@Test
	public void invalidFixedFieldDoesNotHideFollowingField() throws Exception{
		var data     = MemoryData.empty();
		var provider = DataProvider.newVerySimpleProvider(data);
		var pipe     = StandardStructPipe.of(FixedSiblings.class);
		try(var io = data.io()){ pipe.write(provider, io, new FixedSiblings()); }
		long offset = 0;
		for(var field : pipe.getSpecificFields()){
			if(field.getType() == Mode.class || field instanceof BitFieldMerger<?>){
				try(var io = data.ioAt(offset)){ io.writeInt1(0xFF); }
				break;
			}
			offset += field.getSizeDescriptor().getFixed(WordSpace.BYTE).orElseThrow();
		}
		var result = FieldReader.readFields(provider, pipe, DataPos.absolute(0), null, "FixedSiblings");
		assertFalse(result.failures().isEmpty());
		assertTrue(result.fields().stream().anyMatch(f -> f.field().getName().equals("last") && f.value().equals(333)));
	}
	
	private static final PrimitiveBuffer.FontRednerer FONT = new PrimitiveBuffer.FontRednerer(){
		@Override
		public boolean canDisplay(char c)                               { return false; }
		@Override
		public DrawFont.Bounds getStringBounds(String text, float scale){ return new DrawFont.Bounds(text.length()*scale/2, scale); }
	};
	private static GridScene scene(byte[] bytes) throws Exception{
		var buffer = new MultiRendererBuffer.TokenBuilder(FONT);
		var result = new GridScene(buffer, new SessionSetView.FrameData(MemoryData.viewOf(bytes), IPC.RangeSet.EMPTY, ""),
		                           new GridUtils.ByteGridSize(16, 20, new Extent2D(320, 600)));
		result.build();
		var coverage = new BitSet(bytes.length);
		for(var token : buffer.tokens()){
			if(token instanceof PrimitiveBuffer.TokenSet.ByteEvents events){
				for(var event : events.tokens())
					for(var range : event.ranges()){
						assertTrue(range.from()>=0 && range.to()<=bytes.length, "Corruption never uploads addresses outside the snapshot");
						coverage.set(range.from(), range.to());
					}
			}
		}
		assertEquals(coverage.cardinality(), bytes.length, "Every available byte remains visible");
		return result;
	}
	
	@Test
	public void fieldFailurePreservesTheDecodedPrefix() throws Exception{
		var data     = MemoryData.empty();
		var provider = DataProvider.newVerySimpleProvider(data);
		var pipe     = StandardStructPipe.of(Pair.class);
		try(var io = data.io()){ pipe.write(provider, io, new Pair()); }
		var broken = DataProvider.newVerySimpleProvider(MemoryData.viewOf(data.read(0, 6)));
		var result = FieldReader.readFields(broken, pipe, DataPos.absolute(0), null, "Pair");
		assertEquals(result.fields().size(), 1);
		assertEquals(result.fields().getFirst().field().getName(), "first");
		assertEquals(result.fields().getFirst().value(), 111);
		assertEquals(result.pos().size(), 4L);
		assertEquals(result.failures().size(), 1);
		assertEquals(result.failures().getFirst().path(), "Pair.second");
		assertEquals(result.failures().getFirst().pos().range().from(), 4L);
	}
	
	@Test
	public void trailingCorruptionIncludesItsLastByte() throws Exception{
		var cluster = Cluster.emptyMem();
		var source  = cluster.getSource();
		int size    = Math.toIntExact(source.getIOSize());
		var bytes   = Arrays.copyOf(source.read(0, size), size + 1);
		bytes[size] = (byte)0xFF;
		var scene = scene(bytes);
		var error = scene.messages.collect(size).stream().filter(m -> m.message().startsWith("Unreadable physical extent")).findFirst().orElseThrow();
		assertEquals(error.range().from(), (long)size);
		assertEquals(error.range().to(), (long)size + 1);
		assertTrue(scene.messages.collect(MagicID.size()).stream().anyMatch(m -> m.message().startsWith("Hovered chunk:")));
	}
	
	@Test
	public void recoversFreeExtentAfterDamagedHeaderBytes() throws Exception{
		int damaged = MagicID.size(), start = damaged + 3;
		var data    = MemoryData.of(new byte[start + 32]);
		try(var io = data.io()){
			MagicID.write(io);
			io.write(new byte[]{(byte)0xFF, (byte)0xFF, (byte)0xFF});
		}
		new FreeChunk(ChunkPointer.of(start), 32, ChunkPointer.NULL).write(data);
		var scene = scene(data.read(0, start + 32));
		for(int i = damaged; i<start; i++){
			assertTrue(scene.messages.collect(i).stream().anyMatch(m -> m.message().startsWith("Unreadable physical extent")));
		}
		assertTrue(scene.messages.collect(start).stream().anyMatch(m -> m.message().startsWith("Free extent header:")));
		assertFalse(scene.messages.collect(start).stream().anyMatch(m -> m.message().startsWith("Unreadable physical extent")));
	}
	
	@Test
	public void brokenMetadataDoesNotMisidentifyValidMagicOrLoseChunkHeaders() throws Exception{
		var cluster = Cluster.emptyMem();
		int size    = Math.toIntExact(cluster.getSource().getIOSize());
		var bytes   = cluster.getSource().read(0, size);
		var root    = cluster.getFirstChunk();
		Arrays.fill(bytes, Math.toIntExact(root.dataStart()), Math.toIntExact(root.dataStart() + root.getSize()), (byte)0xFF);
		var scene = scene(bytes);
		assertFalse(scene.messages.collect(0).stream().anyMatch(m -> m.message().contains("Does not have valid magic")));
		assertTrue(scene.messages.collect(root.dataStart()).stream().anyMatch(m -> m.message().startsWith("Database metadata")));
		assertTrue(scene.messages.collect(root.getPtr().getValue()).stream().anyMatch(m -> m.message().contains("bodyNumSize")));
	}
	
	@org.testng.annotations.DataProvider
	public Object[][] branchFaults(){ return new Object[][]{{false}, {true}}; }
	
	@Test(dataProvider = "branchFaults")
	public void corruptedDummyMapKeyDoesNotHideHealthyEntries(boolean damagedHeader) throws Exception{
		var                    cluster = Cluster.init(MemoryData.empty());
		IOMap<Integer, String> map     = cluster.roots().request(0, IOMap.class, Integer.class, String.class);
		for(int i = 0; i<20; i++){
			var value = ("int(" + map.size() + ")").repeat(new RawRandom(cluster.getSource().getIOSize() + map.size()).nextInt(20));
			map.put((int)map.size(), value);
		}
		int size  = Math.toIntExact(cluster.getSource().getIOSize());
		var bytes = cluster.getSource().read(0, size);
		
		var  healthy  = scene(bytes);
		var  expected = new HashMap<Long, String>();
		long fault    = -1;
		for(int i = 0; i<bytes.length; i++){
			for(var m : healthy.messages.collect(i)){
				if(m.message().matches(".*key: [0-9]+$")){
					assertFalse(healthy.messages.collect(i).stream().anyMatch(h -> h.message().equals("Unused capacity")), "Decoded key at " + i + ": " + healthy.messages.collect(i));
				}
				if(m.message().matches(".*key: [0-9]+$") && !m.message().endsWith("key: 4")) expected.put(m.range().from(), m.message());
				if(m.message().endsWith("key: 4")) fault = m.range().from();
			}
		}
		for(int key = 0; key<20; key++){
			if(key == 4) continue;
			String suffix = "key: " + key;
			assertTrue(expected.values().stream().anyMatch(m -> m.endsWith(suffix)), "Entry " + key + " has a key annotation");
		}
		assertTrue(fault>=0, "Located serialized entry key 4");
		if(damagedHeader){
			fault = healthy.messages.collect(fault).stream().filter(m -> m.message().startsWith("Hovered chunk:")).findFirst().orElseThrow().range().from();
		}
		int damagedByte = damagedHeader? 0xFF : 0;
		try(var io = cluster.getSource().ioAt(fault)){ io.writeInt1(damagedByte); }
		assertNotNull(map.get(19), "Regular user code can read an unaffected branch");
		bytes[Math.toIntExact(fault)] = (byte)damagedByte;
		var broken          = scene(bytes);
		var referenceErrors = new ArrayList<RangeMessageSpace.Message>();
		for(int i = 0; i<bytes.length; i++){
			for(var error : broken.errors.collect(i)) if(error.message().startsWith("Reference ")) referenceErrors.add(error);
		}
		assertFalse(referenceErrors.isEmpty(), "Failed struct marks its parent reference with a stack trace");
		assertTrue(referenceErrors.getFirst().message().contains("\tat "), "Full stack trace available");
		var parent = referenceErrors.getFirst().range().from();
		assertTrue(broken.messages.collect(parent).stream().anyMatch(m ->
			                                                             m.hoverEffect() instanceof RangeMessageSpace.HoverEffect.Outline o && o.color().equals(Col.RED)), "Parent pointer has red styling");
		var hover = new MultiRendererBuffer.TokenBuilder(FONT);
		broken.renderHover(hover, parent, 1);
		assertTrue(StreamSupport.stream(hover.tokens().spliterator(), false).filter(t -> t instanceof PrimitiveBuffer.TokenSet.Lines)
		                        .map(t -> (PrimitiveBuffer.TokenSet.Lines)t).flatMap(t -> t.paths().stream())
		                        .anyMatch(path -> path instanceof Path.BezierCurve curve &&
		                                          curve.color().r()>curve.color().g() && curve.color().r()>curve.color().b()), "Outgoing failed reference spline is red");
		for(var entry : expected.entrySet()){
			assertTrue(broken.messages.collect(entry.getKey()).stream().anyMatch(m -> m.message().equals(entry.getValue())),
			           "Healthy branch remains annotated: " + entry + "; failures=" + referenceErrors);
		}
	}
	
	@Test
	public void emptyAndTruncatedMagicSnapshotsStillBuild() throws Exception{
		for(int size = 0; size<MagicID.size(); size++){
			var bytes = new byte[size];
			for(int i = 0; i<size; i++) bytes[i] = MagicID.get(i);
			scene(bytes);
		}
	}
}
