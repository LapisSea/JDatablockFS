package com.lapissea.dfs.inspect;

import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.dfs.objects.collections.IOList;
import com.lapissea.dfs.objects.collections.IOMap;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.field.annotations.IOCompression;
import com.lapissea.dfs.type.field.annotations.IOUnsafeValue;
import com.lapissea.dfs.type.field.annotations.IOValue;
import com.lapissea.dfs.utils.RawRandom;
import com.lapissea.util.LogUtil;

import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Optional;

public final class LogServerDummyData{
	
	public static void main(String[] args){
		proxiedFields();
	}
	
	/// Every field kind that stores its value in another field: see [com.lapissea.dfs.type.field.IOField#getStorageProxy()]
	@IOValue
	public static class Proxied extends IOInstance.Managed<Proxied>{
		private Optional<String>  opt;
		private Optional<Integer> optNum;
		@IOCompression(IOCompression.Type.RLE)
		private byte[]            packed;
		@IOCompression(IOCompression.Type.RLE)
		private ByteBuffer        packedBuf;
		@IOUnsafeValue
		private Type              type;
		
		public Proxied(){ }
		public Proxied(int i){
			opt = i%3 == 0? Optional.empty() : Optional.of("opt" + i);
			optNum = i%2 == 0? Optional.of(i*1000) : Optional.empty();
			packed = new byte[8 + i*4];
			for(int j = 0; j<packed.length; j++) packed[j] = (byte)(j/6);
			packedBuf = ByteBuffer.wrap(new byte[]{1, 1, 1, 1, 1, 2, 2, 2, 2, 3, (byte)i});
			type = List.of(String.class, Integer.class, Proxied.class, long.class).get(i%4);
		}
	}
	
	static void proxiedFields(){
		try(var remote = new DBLogConnection.OfRemote();
		    var ses = remote.openSession("proxiedFields")){
			var dst = MemoryData.builder().withOnWrite(ses.getIOHook()).build();
			
			var cluster = Cluster.init(dst);
			cluster.roots().provide(0, new Proxied(1));
			IOList<Proxied> list = cluster.roots().request(1, IOList.class, Proxied.class);
			for(int i = 0; i<8; i++){
				list.add(new Proxied(i));
			}
			
			LogUtil.println("======= Sent frame =======");
		}catch(Throwable e){
			new RuntimeException("Failed to send dummy data", e).printStackTrace();
			System.exit(1);
		}
	}
	
	static void empty(){
		try{
			var mem = Cluster.emptyMem();
			mem.roots().provide(69, "This is a test!!! :D");
			
			try(var remote = new DBLogConnection.OfRemote()){
				try(var ses = remote.openSession("test")){
					var dst = MemoryData.builder().withOnWrite(ses.getIOHook()).build();
					mem.getSource().transferTo(dst, true);
				}
				LogUtil.println("======= Sent frame =======");
				
				remote.openSession("empty").close();
				LogUtil.println("======= Sent empty frame =======");
			}
		}catch(Throwable e){
			new RuntimeException("Failed to send dummy data", e).printStackTrace();
			System.exit(1);
		}
	}
	static void mapAdd(){
		try(var remote = new DBLogConnection.OfRemote();
		    var ses = remote.openSession("bigMap")){
			var dst = MemoryData.builder().withOnWrite(ses.getIOHook()).build();
			
			var                    cluster = Cluster.init(dst);
			IOMap<Integer, String> map     = cluster.roots().request(0, IOMap.class, Integer.class, String.class);
			
				for(int i = 0; i<1000; i++){
					var val = ("int(" + map.size() + ")").repeat(new RawRandom(dst.getIOSize() + map.size()).nextInt(20));
					map.put((int)map.size(), val);
				}
			
			LogUtil.println("======= Sent frame =======");
		}catch(Throwable e){
			new RuntimeException("Failed to send dummy data", e).printStackTrace();
			System.exit(1);
		}
	}
}
