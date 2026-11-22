package com.lapissea.dfs.inspect.display.grid;

import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.inspect.IPC;
import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.renderers.MultiRendererBuffer;
import com.lapissea.dfs.inspect.display.renderers.PrimitiveBuffer;
import com.lapissea.dfs.inspect.display.vk.wrap.Extent2D;
import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.objects.text.AutoText;
import com.lapissea.dfs.tools.DrawFont;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.field.annotations.IOValue;
import org.testng.annotations.Test;

import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

public class GridElementsTest{
	public enum Choice{A, B, C, D, E}
	
	@IOValue
	public static class Child extends IOInstance.Managed<Child>{
		public int value;
		public Child()         { }
		public Child(int value){ this.value = value; }
	}
	
	@IOValue
	public static class Values extends IOInstance.Managed<Values>{
		public float[]      floats       = {1.25F, -2.5F, 9};
		public String[]     strings      = {"ASCII", "Ž😀", ""};
		public List<String> textList     = List.of("hello", "世界");
		public String       text         = "Decoded Ž😀 text";
		public Child[]      children     = {new Child(11), new Child(22)};
		public List<Child>  childrenList = List.of(new Child(33), new Child(44));
		public List<Choice> choices      = List.of(Choice.A, Choice.B, Choice.C, Choice.D, Choice.E, Choice.A, Choice.B);
		public Values(){ }
	}
	
	private record Fixture(Cluster cluster, Values values, DataPos pos, FieldReader.ResSet<Values> result){ }
	private static Fixture fixture() throws Exception{
		return fixture(new Values(), 8192);
	}
	private static Fixture fixture(Values values, int allocation) throws Exception{
		var cluster = Cluster.emptyMem();
		var pipe    = StandardStructPipe.of(Values.class);
		var chunk   = AllocateTicket.bytes(allocation).submit(cluster);
		try(var io = chunk.io()){ pipe.write(cluster, io, values); }
		var pos = new DataPos(chunk.getPtr(), 0);
		return new Fixture(cluster, values, pos, FieldReader.readFields(cluster, pipe, pos, null, "Values"));
	}
	
	@Test
	public void largeCollectionsBoundAnnotationsAndReportRemainingElements() throws Exception{
		var values = new Values();
		values.floats = new float[10_002];
		var fixture  = fixture(values, 65_536);
		var elements = field(fixture, "floats").elements();
		assertEquals(elements.size(), 10_001);
		assertEquals(elements.getLast().value(), "… 2 more elements");
		assertEquals(elements.getLast().pos().size(), 0L);
	}
	private static FieldReader.Res<?, ?> field(Fixture fixture, String name){
		return fixture.result().fields().stream().filter(f -> f.field().getName().equals(name)).findFirst().orElseThrow();
	}
	
	@Test
	public void elementRangesMatchRealVariableLengthSerialization() throws Exception{
		var fixture = fixture();
		var floats  = field(fixture, "floats");
		assertEquals(floats.elements().size(), 3);
		for(int i = 0; i<3; i++){
			var element = floats.elements().get(i);
			assertEquals(element.pos().size(), 4L);
			try(var io = element.pos().open(fixture.cluster())){ assertEquals(io.readFloat4(), fixture.values().floats[i]); }
		}
		for(String name : List.of("strings", "textList")){
			var  collection = field(fixture, name);
			long total      = 0;
			for(var element : collection.elements()){
				try(var io = element.pos().open(fixture.cluster())){
					assertEquals(AutoText.Info.PIPE.readNew(fixture.cluster(), io, null).getData(), element.value());
				}
				assertEquals(((AutoText)element.inner().value()).getData(), element.value());
				total += element.pos().size();
			}
			assertEquals(total, collection.pos().size());
		}
		assertEquals(field(fixture, "text").value(), fixture.values().text);
		for(String name : List.of("children", "childrenList")){
			var collection = field(fixture, name);
			assertEquals(collection.elements().size(), 2);
			for(var element : collection.elements()) assertEquals(((Child)element.inner().value()).value, ((Child)element.value()).value);
		}
	}
	
	@Test
	public void packedEnumElementsCoverCrossByteBoundaries() throws Exception{
		var fixture  = fixture();
		var elements = field(fixture, "choices").elements();
		assertEquals(elements.size(), 7);
		assertEquals(elements.get(2).bitOffset(), 6);
		assertEquals(elements.get(2).bitSize(), 3);
		assertEquals(elements.get(2).pos().size(), 2L, "Third enum crosses a byte boundary");
		assertEquals(elements.get(3).bitOffset(), 1);
		assertEquals(elements.get(3).pos().range().from(), elements.getFirst().pos().range().from() + 1);
	}
	
	@Test
	public void sceneShowsDecodedTextAndIndexedElements() throws Exception{
		var fixture = fixture();
		fixture.cluster().roots().builder("elements").withGenerator(fixture::values).request();
		var font = new PrimitiveBuffer.FontRednerer(){
			@Override
			public boolean canDisplay(char c)                              { return true; }
			@Override
			public DrawFont.Bounds getStringBounds(String text, float size){ return new DrawFont.Bounds(text.length()*size/2, size); }
		};
		var target = new MultiRendererBuffer.TokenBuilder(font);
		var grid   = new GridUtils.ByteGridSize(64, 20, new Extent2D(1280, 1000));
		var scene  = new GridScene(target, new SessionSetView.FrameData(fixture.cluster().getSource(), IPC.RangeSet.EMPTY, ""), grid);
		scene.build();
		boolean decoded = false, indexed = false;
		for(long i = 0; i<fixture.cluster().getSource().getIOSize(); i++){
			for(var message : scene.messages.collect(i)){
				decoded |= message.message().contains("Decoded Ž😀 text");
				indexed |= message.message().contains("floats[1]: -2.5");
			}
			if(decoded && indexed) break;
		}
		assertTrue(decoded, "Text payload labels and hover messages contain the decoded string");
		assertTrue(indexed, "Individual elements have indexed values");
	}
}
