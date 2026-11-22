package com.lapissea.dfs.inspect.display.grid;

import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.io.instancepipe.StructPipe;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.field.annotations.IOValue;
import org.testng.annotations.Test;

import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

public class GridGeneratedPipeTest{
	
	@IOValue
	public static class Child extends IOInstance.Managed<Child>{
		public int value;
		public Child()         { }
		public Child(int value){ this.value = value; }
	}
	
	/// Special, so it gets a generated pipe without changing the global pipe optimization
	@IOValue
	@StructPipe.Special
	public static class Holder extends IOInstance.Managed<Holder>{
		@IOValue.Generic
		public Object dyn  = new Child(123);
		public int    tail = 456;
		public Holder(){ }
	}
	
	@Test
	public void dynamicInstanceInsideAGeneratedPipeIsRead() throws Exception{
		var cluster = Cluster.emptyMem();
		var pipe    = StandardStructPipe.of(Holder.class);
		assertTrue(pipe instanceof StructPipe.SpecializedImplementation, "Holder must use a generated pipe for this test: " + pipe);
		
		var chunk = AllocateTicket.bytes(64).submit(cluster);
		try(var io = chunk.io()){ pipe.write(cluster, io, new Holder()); }
		
		var res = FieldReader.readFields(cluster, pipe, new DataPos(chunk.getPtr(), 0), null, "Holder");
		assertEquals(res.failures(), List.of());
		
		var dyn = res.fields().stream().filter(f -> f.field().getName().equals("dyn")).findFirst().orElseThrow();
		assertEquals(((Child)dyn.value()).value, 123);
		assertEquals(dyn.inner().fields().getFirst().value(), 123);
		
		var tail = res.fields().stream().filter(f -> f.field().getName().equals("tail")).findFirst().orElseThrow();
		assertEquals(tail.value(), 456);
	}
}
