package com.lapissea.dfs.inspect.display.grid;

import com.lapissea.dfs.core.DataProvider;
import com.lapissea.dfs.core.chunk.Chunk;
import com.lapissea.dfs.inspect.display.grid.read.BitMergerInspectRead;
import com.lapissea.dfs.inspect.display.grid.read.CollectionInspectRead;
import com.lapissea.dfs.inspect.display.grid.read.FieldInspectRead;
import com.lapissea.dfs.inspect.display.grid.read.ManagedRefInspectRead;
import com.lapissea.dfs.inspect.display.grid.read.SimpleReadInspectRead;
import com.lapissea.dfs.inspect.display.grid.read.UnmanagedRefInspectRead;
import com.lapissea.dfs.io.RandomIO;
import com.lapissea.dfs.io.instancepipe.StructPipe;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.type.GenericContext;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.IOType;
import com.lapissea.dfs.type.Struct;
import com.lapissea.dfs.type.VarPool;
import com.lapissea.dfs.type.WordSpace;
import com.lapissea.dfs.type.compilation.helpers.ProxyBuilder;
import com.lapissea.dfs.type.field.FieldNames;
import com.lapissea.dfs.type.field.IOField;
import com.lapissea.dfs.type.field.fields.RefField;
import com.lapissea.dfs.type.field.fields.reflection.BitFieldMerger;
import com.lapissea.iterableplus.Iters;
import com.lapissea.util.TextUtil;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class FieldReader{
	
	public static Object unwrapBuilder(Object value){
		if(!(value instanceof ProxyBuilder<?> builder)) return value;
		try{
			return builder.build();
		}catch(RuntimeException|AssertionError|StackOverflowError e){
			return value;
		}
	}
	public static String structName(IOInstance<?> value){
		return stripBuilder(value.getThisStruct().cleanName());
	}
	public static String structFullName(IOInstance<?> value){
		return stripBuilder(value.getThisStruct().getFullName());
	}
	public static String displayString(Object value){
		return stripBuilder(TextUtil.toString(unwrapBuilder(value)));
	}
	private static final String BUILDER_POSTFIX = "€Builder";
	private static String stripBuilder(String name){
		return name.replace(BUILDER_POSTFIX, "");
	}
	
	public record Element(
		int index, Object value,
		DataPos.Sized pos, int bitOffset, int bitSize,
		ResSet<?> inner, DataPos.Sized header,
		String headerValue, FieldInspectRead.ReferenceInfo reference
	){
		public Element(int index, Object value, DataPos.Sized pos, int bitOffset, int bitSize, ResSet<?> inner, DataPos.Sized header, String headerValue){
			this(index, value, pos, bitOffset, bitSize, inner, header, headerValue, null);
		}
		public Element(int index, Object value, DataPos.Sized pos, int bitOffset, int bitSize, ResSet<?> inner){
			this(index, value, pos, bitOffset, bitSize, inner, null, null);
		}
	}
	
	public record ReadFailure(String path, DataPos.Sized pos, Throwable error){ }
	
	public record Res<T extends IOInstance<T>, V>(
		IOField<T, V> field, V value, DataPos.Sized pos, FieldInspectRead.ReferenceInfo reference, ResSet<?> inner, List<Element> elements
	){
		public Res(IOField<T, V> field, V value, DataPos.Sized pos, FieldInspectRead.ReferenceInfo reference, ResSet<?> inner){
			this(field, value, pos, reference, inner, List.of());
		}
		
		public Res<T, V> withElements(List<Element> elements){
			return new Res<>(field, value, pos, reference, inner, List.copyOf(elements));
		}
		public Res<T, V> withInner(ResSet<?> inner){
			return new Res<>(field, value, pos, reference, inner, elements);
		}
		public Res<T, V> withRef(DataPos.Sized origin, DataPos ref, Class<?> type, FieldReader.ResSet<?> value){
			return withRef(new FieldInspectRead.ReferenceInfo(origin, ref, type, value));
		}
		public Res<T, V> withRef(FieldInspectRead.ReferenceInfo reference){
			return new Res<>(field, value, pos, reference, inner, elements);
		}
	}
	public static <T extends IOInstance<T>, V> Res<T, V> res(IOField<T, V> field, V value, DataPos.Sized pos){
		return new Res<>(field, value, pos, null, null);
	}
	
	public record ResSet<T extends IOInstance<T>>(
		T value, DataPos.Sized pos, List<Res<T, ?>> fields, VarPool<T> ioPool, List<ReadFailure> failures
	){
		public ResSet(T value, DataPos.Sized pos, List<Res<T, ?>> fields, VarPool<T> ioPool){
			this(value, pos, fields, ioPool, List.of());
		}
		public ResSet(T value, DataPos.Sized pos, List<Res<T, ?>> fields){
			this(value, pos, fields, null);
		}
		public static <T extends IOInstance<T>> ResSet<T> empty(){
			return new FieldReader.ResSet<>(null, DataPos.Sized.ofRange(0, 0), List.of());
		}
	}
	
	private static <T extends IOInstance<T>> ResSet<T> getChunkFields(DataProvider dataProvider, StructPipe<T> pipe, long offset) throws IOException{
		var ch     = dataProvider.getChunk(ChunkPointer.of(offset));
		var ioPool = Chunk.PIPE.makeIOPool();
		var pos    = offset;
		
		List<Res<Chunk, ?>> fields = new ArrayList<>(pipe.getSpecificFields().size());
		
		for(var field : Chunk.PIPE.getSpecificFields()){
			var valueSize   = field.getSizeDescriptor().calcUnknown(ioPool, dataProvider, ch, WordSpace.BYTE);
			var valueOffset = pos;
			pos += valueSize;
			Object value = field instanceof BitFieldMerger<?> merger? BitMergerInspectRead.values((BitFieldMerger<Chunk>)merger, ioPool, ch) : field.get(ioPool, ch);
			
			var dataPos = DataPos.Sized.ofRange(valueOffset, valueSize);
			
			FieldInspectRead.ReferenceInfo ref = null;
			
			if(field.getType() == ChunkPointer.class && ch.hasNextPtr()){
				ref = new FieldInspectRead.ReferenceInfo(
					dataPos,
					DataPos.from(ch.getNextPtr()),
					ChunkPointer.class,
					ResSet.empty()
				);
			}
			
			//noinspection unchecked
			fields.add(new Res<>((IOField<Chunk, ? super Object>)field, value, dataPos, ref, null));
		}
		
		//noinspection unchecked
		return (ResSet<T>)new ResSet<>(ch, DataPos.Sized.ofRange(offset, pos - offset), fields, ioPool);
	}
	
	public static <T extends IOInstance<T>> ResSet<T> readFields(
		DataProvider dataProvider, StructPipe<T> pipe, DataPos pos, GenericContext genericContext, String path
	) throws IOException{
		if(pipe.getType().getType() == Chunk.class){
			assert pos.ptr().isNull();
			return getChunkFields(dataProvider, pipe, pos.offset());
		}
		
		return readManaged(dataProvider, pipe, pos, genericContext, path);
	}
	
	public static <T extends IOInstance<T>> ResSet<T> readManaged(
		DataProvider dataProvider, StructPipe<T> pipe, DataPos pos, GenericContext genericContext, String path
	) throws IOException{
		if(pipe.getType() instanceof Struct.Unmanaged){
			throw new IllegalArgumentException(pipe.getType().cleanFullName());
		}
		List<Res<T, ?>>   fields   = new ArrayList<>(pipe.getSpecificFields().size());
		List<ReadFailure> failures = new ArrayList<>();
		
		try(RandomIO src = pos.open(dataProvider)){
			var ioPool = pipe.makeIOPool();
			T   inst   = pipe.getType().make();
			
			var lastPos = src.getPos();
			var start   = lastPos;
			
			var ctx = new FieldInspectRead.ReadCtx<>(
				path, dataProvider, null, ioPool, genericContext, src, inst, false, pipe
			);
			
			for(var field : pipe.getSpecificFields()){
				var  fCtx       = ctx.withField(field, false);
				long fieldStart = src.getPos();
				var  fixedSize  = field.getSizeDescriptor().getFixed(WordSpace.BYTE);
				try{
					var res = referenceOrigin(readField(fCtx), fields);
					fields.add(res);
					lastPos = res.pos.range().to();
				}catch(IOException|RuntimeException e){
					failures.add(new ReadFailure(path + "." + field.getName(), pos.addOffset(fieldStart - start).withSize(Math.max(1, src.getPos() - fieldStart)), e));
					// Resume only when the next field offset is independently known
					if(fixedSize.isEmpty()) break;
					src.setPos(fieldStart + fixedSize.getAsLong());
				}
			}
			
			return new ResSet<>(inst, pos.withSize(lastPos - start), drawAtStorage(fields), ioPool, List.copyOf(failures));
		}
	}
	
	public static <T extends IOInstance.Unmanaged<T>> ResSet<T> readUnmanaged(
		DataProvider dataProvider, StructPipe<T> pipe, ChunkPointer pos, IOType type, String path
	) throws IOException{
		List<Res<T, ?>>   fields   = new ArrayList<>();
		List<ReadFailure> failures = new ArrayList<>();
		
		var identity = pos.dereference(dataProvider);
		
		try(RandomIO src = identity.io()){
			var ioPool = pipe.makeIOPool();
			
			T inst = ((Struct.Unmanaged<T>)pipe.getType()).make(dataProvider, identity, type);
			
			var lastPos = src.getPos();
			var start   = lastPos;
			
			var ctx = new FieldInspectRead.ReadCtx<>(
				path, dataProvider, null, ioPool, inst.getGenerics(), src, inst, false, pipe
			);
			
			for(var field : Iters.concat(pipe.getSpecificFields(), inst.listUnmanagedFields())){
				var  fCtx       = ctx.withField(field, !pipe.getSpecificFields().contains(field));
				long fieldStart = src.getPos();
				var  fixedSize  = field.getSizeDescriptor().getFixed(WordSpace.BYTE);
				try{
					var res = referenceOrigin(readField(fCtx), fields);
					fields.add(res);
					lastPos = res.pos.range().to();
				}catch(IOException|RuntimeException e){
					failures.add(new ReadFailure(path + "." + field.getName(), new DataPos(pos, fieldStart - start).withSize(Math.max(1, src.getPos() - fieldStart)), e));
					if(fixedSize.isEmpty()) break;
					src.setPos(fieldStart + fixedSize.getAsLong());
				}
			}
			
			return new ResSet<>(inst, new DataPos(pos, 0).withSize(lastPos - start), drawAtStorage(fields), ioPool, List.copyOf(failures));
		}
	}
	
	/// Uses [IOField#getStorageProxy()] to draw real value over its storage proxy
	@SuppressWarnings("unchecked")
	private static <T extends IOInstance<T>> List<Res<T, ?>> drawAtStorage(List<Res<T, ?>> fields){
		Map<IOField<T, ?>, Res<T, ?>> owners = new IdentityHashMap<>();
		
		for(var res : fields){
			var storage = storageOf(res.field());
			if(storage == null) continue;
			owners.merge(storage, res, (a, b) -> isProxyOf(a.field(), b.field())? b : a);
		}
		if(owners.isEmpty()) return List.copyOf(fields);
		
		Set<IOField<T, ?>> stored = Collections.newSetFromMap(new IdentityHashMap<>());
		for(var res : fields){
			stored.add(res.field());
			if(res.value() instanceof BitMergerInspectRead.Value<?> bits){
				for(var bit : ((BitMergerInspectRead.Value<T>)bits).values()) stored.add(bit.f());
			}
		}
		
		List<Res<T, ?>> result = new ArrayList<>(fields.size());
		for(var res : fields){
			var storage = storageOf(res.field());
			if(storage != null && stored.contains(storage)) continue;
			
			if(res.value() instanceof BitMergerInspectRead.Value<?> bits){
				var vals = (BitMergerInspectRead.Value<T>)bits;
				result.add(withValue(res, new BitMergerInspectRead.Value<>(Iters.from(vals.values()).map(bit -> {
					var owner = owners.get(bit.f());
					return owner == null? bit : new BitMergerInspectRead.BitVal<>(owner.field(), owner.value(), bit.offset(), bit.size());
				}).toList())));
				
				continue;
			}
			
			var owner = owners.get(res.field());
			result.add(owner == null? res : atStorage(owner, res));
		}
		return List.copyOf(result);
	}
	
	private static <T extends IOInstance<T>> IOField<T, ?> storageOf(IOField<T, ?> field){
		var proxy = field.getStorageProxy();
		if(proxy == null) return null;
		while(proxy.getStorageProxy() != null) proxy = proxy.getStorageProxy();
		return proxy;
	}
	
	private static boolean isProxyOf(IOField<?, ?> proxy, IOField<?, ?> owner){
		for(var f = owner.getStorageProxy(); f != null; f = f.getStorageProxy()){
			if(f == proxy) return true;
		}
		return false;
	}
	
	private static <T extends IOInstance<T>, V> Res<T, V> atStorage(Res<T, V> owner, Res<T, ?> storage){
		return new Res<>(owner.field(), owner.value(), storage.pos(), storage.reference(), storage.inner(), storage.elements());
	}
	
	@SuppressWarnings("unchecked")
	private static <T extends IOInstance<T>, V> Res<T, V> withValue(Res<T, V> res, Object value){
		return new Res<>(res.field(), (V)value, res.pos(), res.reference(), res.inner(), res.elements());
	}
	
	private static <T extends IOInstance<T>, V> Res<T, V> referenceOrigin(Res<T, V> res, List<Res<T, ?>> previous){
		var ref = res.reference();
		if(ref == null || ref.origin().size() != 0) return res;
		var name = FieldNames.ref(res.field().getAccessor());
		for(var field : previous){
			if(field.field().getName().equals(name)) return res.withRef(field.pos(), ref.ref(), ref.type(), ref.value());
		}
		return res;
	}
	
	private static <T extends IOInstance<T>> Res<T, ?> readField(FieldInspectRead.ReadCtx<T> ctx) throws IOException{
		FieldInspectRead reader = getReader(ctx.field);
		return reader.read(ctx);
	}
	private static FieldInspectRead getReader(IOField<?, ?> field){
		if(field instanceof BitFieldMerger){
			return new BitMergerInspectRead();
		}
		
		if(CollectionInspectRead.supports(field)) return new CollectionInspectRead();
		
		if(field instanceof RefField<?, ?> ref){
			if(IOInstance.isUnmanaged(ref.getType())){
				return new UnmanagedRefInspectRead();
			}
			return new ManagedRefInspectRead();
		}
		
		return new SimpleReadInspectRead();
	}
}
