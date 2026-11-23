package com.lapissea.dfs.type.field.fields.reflection;

import com.lapissea.dfs.Utils;
import com.lapissea.dfs.core.DataProvider;
import com.lapissea.dfs.exceptions.UnsupportedCodeGenType;
import com.lapissea.dfs.io.content.ContentReader;
import com.lapissea.dfs.io.content.ContentWriter;
import com.lapissea.dfs.type.GenericContext;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.VarPool;
import com.lapissea.dfs.type.field.BehaviourSupport;
import com.lapissea.dfs.type.field.FieldNames;
import com.lapissea.dfs.type.field.FieldSet;
import com.lapissea.dfs.type.field.IOField;
import com.lapissea.dfs.type.field.SizeDescriptor;
import com.lapissea.dfs.type.field.SpecializedGenerator;
import com.lapissea.dfs.type.field.access.FieldAccessor;
import com.lapissea.dfs.type.field.annotations.IOCompression;
import com.lapissea.dfs.type.field.annotations.IONullability;
import com.lapissea.dfs.type.field.annotations.IOValue;
import com.lapissea.dfs.type.field.fields.NullFlagCompanyField;
import com.lapissea.jorth.CodeArg;
import com.lapissea.jorth.CodeBlock;
import com.lapissea.jorth.exceptions.MalformedJorth;

import java.io.IOException;
import java.util.List;
import java.util.Set;

public final class IOFieldByteArray<T extends IOInstance<T>> extends NullFlagCompanyField<T, byte[]> implements SpecializedGenerator{
	
	@SuppressWarnings("unused")
	private static final class Usage extends FieldUsage.InstanceOf<byte[]>{
		public Usage(){ super(byte[].class, Set.of(IOFieldByteArray.class)); }
		@Override
		public <T extends IOInstance<T>> IOField<T, byte[]> create(FieldAccessor<T> field){
			return new IOFieldByteArray<>(field);
		}
		
		@Override
		public <T extends IOInstance<T>> List<Behaviour<?, T>> annotationBehaviour(Class<IOField<T, ?>> fieldType){
			return List.of(
				Behaviour.of(IOValue.class, BehaviourSupport::collectionLength),
				Behaviour.of(IONullability.class, BehaviourSupport::ioNullability),
				Behaviour.of(IOCompression.class, BehaviourSupport::packCompanion)
			);
		}
	}
	
	private final IOCompression.Type compression;
	private       IOField<T, byte[]> compressed;
	
	private IOFieldPrimitive.FInt<T> arraySize;
	
	public IOFieldByteArray(FieldAccessor<T> accessor){
		super(accessor);
		
		compression = accessor.getAnnotation(IOCompression.class).map(IOCompression::value).orElse(null);
		
		initSizeDescriptor(SizeDescriptor.Unknown.of((ioPool, prov, inst) -> {
			if(compression != null){
				return 0;
			}
			var siz = arraySize.getValue(ioPool, inst);
			if(siz>0) return siz;
			var arr = get(ioPool, inst);
			return arr == null? 0 : arr.length;
		}));
	}
	@Override
	protected Set<TypeFlag> computeTypeFlags(){
		return Set.of(TypeFlag.HAS_NO_POINTERS);
	}
	
	@Override
	public void init(FieldSet<T> fields){
		super.init(fields);
		arraySize = fields.requireExactInt(FieldNames.collectionLen(getAccessor()));
		if(compression != null){
			compressed = fields.requireExact(byte[].class, FieldNames.pack(getAccessor()));
		}
	}
	
	@Override
	public IOField<T, ?> getStorageProxy(){ return compressed; }
	
	private static final byte[] DEFAULT_VAL = new byte[0];
	@Override
	public byte[] get(VarPool<T> ioPool, T instance){
		return getNullable(ioPool, instance, DEFAULT_VAL);
	}
	
	public boolean isNull(VarPool<T> ioPool, T instance){
		return switch(getNullability()){
			case NOT_NULL, NULLABLE -> {
				var raw = rawGet(ioPool, instance);
				yield raw == null;
			}
			case DEFAULT_IF_NULL -> false;
		};
	}
	
	@Override
	public List<ValueGeneratorInfo<T, ?>> getGenerators(){
		if(compression == null){
			return super.getGenerators();
		}
		return Utils.concat(super.getGenerators(), new ValueGeneratorInfo<>(compressed, new ValueGenerator<T, byte[]>(){
			@Override
			public boolean shouldGenerate(VarPool<T> ioPool, DataProvider provider, T instance){
				return compressed.isNull(ioPool, instance);
			}
			@Override
			public byte[] generate(VarPool<T> ioPool, DataProvider provider, T instance, boolean allowExternalMod){
				byte[] raw = get(ioPool, instance);
				//The null flag carries null, pack still needs a value
				return raw == null? new byte[0] : compression.pack(raw);
			}
		}));
	}
	
	@Override
	public void write(VarPool<T> ioPool, DataProvider provider, ContentWriter dest, T instance) throws IOException{
		var arr = get(ioPool, instance);
		if(nullable() && arr == null){
			return;
		}
		if(compression != null){
			return;
		}
		dest.writeInts1(arr);
	}
	@Override
	public void read(VarPool<T> ioPool, DataProvider provider, ContentReader src, T instance, GenericContext genericContext) throws IOException{
		if(compression != null){
			if(nullable() && getIsNull(ioPool, instance)){
				set(ioPool, instance, null);
				return;
			}
			byte[] data;
			try{
				data = compression.unpack(compressed.get(ioPool, instance));
			}catch(IOException e){
				throw new IOException(this + " has invalid data");
			}
			set(ioPool, instance, data);
			return;
		}
		
		byte[] data;
		if(nullable() && getIsNull(ioPool, instance)) data = null;
		else{
			int size = arraySize.getValue(ioPool, instance);
			data = new byte[size];
			src.readFully(data);
		}
		set(ioPool, instance, data);
	}
	@Override
	public void injectSkipField(CodeBlock body, AccessMap accessMap) throws MalformedJorth{
		if(compression != null) return;
		body.get("src").call("skipExact", args -> {
			accessMap.get(arraySize, args);
			args.cast(long.class);
		});
	}
	@Override
	public void injectReadField(CodeBlock body, AccessMap accessMap) throws MalformedJorth, UnsupportedCodeGenType{
		if(compression != null){
			var unpackedBytes = accessMap.temporaryLocalField(byte[].class, "unpackedBytes", body);
			
			CodeArg unpack = blk -> {
				blk.tryRun(bod -> {
					   bod.get(IOCompression.Type.class, compression.name())
					      .call("unpack", args -> accessMap.get(compressed, args))
					      .set(unpackedBytes);
				   })
				   .tryCatch(IOException.class, b -> {
					   b.throwNew(IOException.class, this + " has invalid data");
				   });
			};
			if(nullable()){
				accessMap.get(isNull, body);
				body.ifTrue(b -> b.nullVal(byte[].class).set(unpackedBytes)).elseRun(unpack);
			}else{
				unpack.accept(body);
			}
			
			accessMap.set(getAccessor(), body, b -> b.get(unpackedBytes));
			return;
		}
		
		injectReadFieldNullable(body, accessMap, null, bod -> {
			bod.get("src")
			   .call("readInts1", e -> accessMap.get(arraySize, e));
		});
	}
	
	@Override
	public void skip(VarPool<T> ioPool, DataProvider provider, ContentReader src, T instance, GenericContext genericContext) throws IOException{
		if(compression != null){
			return;
		}
		int size = arraySize.getValue(ioPool, instance);
		src.skipExact(size);
	}
}
