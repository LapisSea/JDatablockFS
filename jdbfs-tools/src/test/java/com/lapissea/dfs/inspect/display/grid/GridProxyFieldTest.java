package com.lapissea.dfs.inspect.display.grid;

import com.lapissea.dfs.core.AllocateTicket;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.inspect.display.grid.read.BitMergerInspectRead;
import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.field.IOField;
import com.lapissea.dfs.type.field.annotations.IOCompression;
import com.lapissea.dfs.type.field.annotations.IOUnsafeValue;
import com.lapissea.dfs.type.field.annotations.IOValue;
import org.testng.annotations.Test;

import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Optional;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class GridProxyFieldTest{
	
	@IOValue
	public static class Proxied extends IOInstance.Managed<Proxied>{
		public Optional<String>  opt       = Optional.of("hello");
		public Optional<Boolean> optBool   = Optional.of(true);
		@IOCompression(IOCompression.Type.RLE)
		public byte[]            packed    = new byte[32];
		@IOCompression(IOCompression.Type.RLE)
		public ByteBuffer        packedBuf = ByteBuffer.wrap(new byte[]{1, 1, 1, 2});
		@IOUnsafeValue
		public Type              type      = String.class;
		public Proxied(){ }
	}
	
	private static FieldReader.ResSet<Proxied> read() throws Exception{
		var cluster = Cluster.emptyMem();
		var pipe    = StandardStructPipe.of(Proxied.class);
		var chunk   = AllocateTicket.bytes(256).submit(cluster);
		try(var io = chunk.io()){ pipe.write(cluster, io, new Proxied()); }
		return FieldReader.readFields(cluster, pipe, new DataPos(chunk.getPtr(), 0), null, "Proxied");
	}
	
	private static List<IOField<Proxied, ?>> shownFields(FieldReader.ResSet<Proxied> res){
		return res.fields().stream().<IOField<Proxied, ?>>mapMulti((rf, out) -> {
			if(rf.value() instanceof BitMergerInspectRead.Value<?> bits){
				for(var bit : bits.values()) out.accept((IOField<Proxied, ?>)bit.f());
			}else out.accept(rf.field());
		}).toList();
	}
	
	@Test
	public void proxiesAreNotShown() throws Exception{
		var shown = shownFields(read());
		for(var field : shown){
			assertFalse(shown.contains(field.getStorageProxy()), field.getStorageProxy() + " is the storage of " + field);
		}
	}
	
	@Test
	public void ownersAreShownAtTheirStorage() throws Exception{
		var res   = read();
		var shown = shownFields(res);
		for(var field : StandardStructPipe.of(Proxied.class).getSpecificFields()){
			if(field.getStorageProxy() != null) assertTrue(shown.contains(field), field + " is not shown");
		}
		for(var rf : res.fields()){
			if(rf.field().getStorageProxy() == null) continue;
			assertTrue(rf.pos().size()>0, rf.field() + " has no size");
			assertEquals(rf.value(), rf.field().get(res.ioPool(), res.value()));
		}
	}
}
