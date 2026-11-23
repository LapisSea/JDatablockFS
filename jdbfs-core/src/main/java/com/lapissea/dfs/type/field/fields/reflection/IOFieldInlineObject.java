package com.lapissea.dfs.type.field.fields.reflection;

import com.lapissea.dfs.Utils;
import com.lapissea.dfs.core.DataProvider;
import com.lapissea.dfs.exceptions.UnsupportedCodeGenType;
import com.lapissea.dfs.io.content.ContentReader;
import com.lapissea.dfs.io.content.ContentWriter;
import com.lapissea.dfs.io.instancepipe.FixedVaryingStructPipe;
import com.lapissea.dfs.io.instancepipe.StandardStructPipe;
import com.lapissea.dfs.io.instancepipe.StructPipe;
import com.lapissea.dfs.type.GenericContext;
import com.lapissea.dfs.type.GetAnnotation;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.Struct;
import com.lapissea.dfs.type.VarPool;
import com.lapissea.dfs.type.WordSpace;
import com.lapissea.dfs.type.field.BehaviourSupport;
import com.lapissea.dfs.type.field.IOField;
import com.lapissea.dfs.type.field.SizeDescriptor;
import com.lapissea.dfs.type.field.SpecializedGenerator;
import com.lapissea.dfs.type.field.VaryingSize;
import com.lapissea.dfs.type.field.access.FieldAccessor;
import com.lapissea.dfs.type.field.annotations.IONullability;
import com.lapissea.dfs.type.field.annotations.IOValue;
import com.lapissea.dfs.type.field.fields.NullFlagCompanyField;
import com.lapissea.dfs.utils.IOUtils;
import com.lapissea.iterableplus.Iters;
import com.lapissea.jorth.CodeBlock;
import com.lapissea.jorth.exceptions.MalformedJorth;
import com.lapissea.util.UtilL;

import java.io.IOException;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

public final class IOFieldInlineObject<CTyp extends IOInstance<CTyp>, ValueType extends IOInstance<ValueType>> extends NullFlagCompanyField<CTyp, ValueType> implements SpecializedGenerator{
	
	@SuppressWarnings({"unused", "rawtypes", "unchecked"})
	private static final class Usage implements FieldUsage{
		@Override
		public <T extends IOInstance<T>> IOField<T, IOInstance> create(FieldAccessor<T> field){
			Class<?> raw       = field.getType();
			var      unmanaged = !IOInstance.isManaged(raw);
			
			if(unmanaged){
				return new IOFieldUnmanagedObjectReference(field);
			}
			if(field.hasAnnotation(IOValue.Reference.class)){
				return new IOFieldObjectReference<>(field);
			}
			return new IOFieldInlineObject<>(field);
		}
		@Override
		public boolean isCompatible(Type type, GetAnnotation annotations){
			return !IOFieldInlineSealedObject.isCompatible(type) &&
			       UtilL.instanceOf(Utils.typeToRaw(type), getType());
		}
		public Class<IOInstance> getType(){ return IOInstance.class; }
		@Override
		@SuppressWarnings("rawtypes")
		public Set<Class<? extends IOField>> listFieldTypes(){
			return Set.of(IOFieldUnmanagedObjectReference.class, IOFieldObjectReference.class, IOFieldInlineObject.class);
		}
		@Override
		public <T extends IOInstance<T>> List<Behaviour<?, T>> annotationBehaviour(Class<IOField<T, ?>> fieldType){
			return List.of(
				Behaviour.of(IOValue.Reference.class, BehaviourSupport::reference),
				Behaviour.<IONullability, T>of(IONullability.class, BehaviourSupport::ioNullability)
				         .disableIf((field, ann) -> !IOInstance.isManaged(field.getType()) || field.hasAnnotation(IOValue.Reference.class))
			);
		}
	}
	
	
	private final StructPipe<ValueType> instancePipe;
	private final boolean               fixed;
	private final Supplier<ValueType>   createDefaultIfNull;
	
	public IOFieldInlineObject(FieldAccessor<CTyp> accessor){
		this(accessor, null);
	}
	private IOFieldInlineObject(FieldAccessor<CTyp> accessor, VaryingSize.Provider varProvider){
		super(accessor);
		this.fixed = varProvider != null;
		
		@SuppressWarnings("unchecked")
		var struct = (Struct<ValueType>)Struct.ofUnknown(getType());
		if(fixed){
			instancePipe = FixedVaryingStructPipe.tryVarying(struct, varProvider);
		}else{
			instancePipe = StandardStructPipe.of(struct);
		}
		
		var desc = instancePipe.getSizeDescriptor();
		
		var fixedSiz = desc.getFixed();
		if(fixedSiz.isPresent() && (fixed || !nullable())){
			initSizeDescriptor(SizeDescriptor.Fixed.of(WordSpace.BYTE, desc.requireFixed(WordSpace.BYTE)));
		}else{
			initSizeDescriptor(SizeDescriptor.Unknown.of(
				desc.getWordSpace(),
				nullable()? 0 : desc.getMin(),
				desc.getMax(),
				(ioPool, prov, inst) -> {
					var val = get(ioPool, inst);
					if(val == null){
						if(!nullable()) throw new NullPointerException();
						return 0;
					}
					return desc.calcUnknown(instancePipe.makeIOPool(), prov, val, desc.getWordSpace());
				}
			));
		}
		createDefaultIfNull = () -> instancePipe.getType().make();
	}
	@Override
	protected Set<TypeFlag> computeTypeFlags(){
		return Iters.of(
			TypeFlag.IO_INSTANCE,
			instancePipe.getType().getCanHavePointers()? null : TypeFlag.HAS_NO_POINTERS
		).nonNulls().toModSet();
	}
	
	@Override
	public ValueType get(VarPool<CTyp> ioPool, CTyp instance){
		return getNullable(ioPool, instance, createDefaultIfNull);
	}
	@Override
	public boolean isNull(VarPool<CTyp> ioPool, CTyp instance){
		return isNullRawNullable(ioPool, instance);
	}
	
	@Override
	public void set(VarPool<CTyp> ioPool, CTyp instance, ValueType value){
		super.set(ioPool, instance, switch(getNullability()){
			case DEFAULT_IF_NULL, NULLABLE -> value;
			case NOT_NULL -> Objects.requireNonNull(value);
		});
	}
	
	@Override
	public IOField<CTyp, ValueType> maxAsFixedSize(VaryingSize.Provider varProvider){
		return new IOFieldInlineObject<>(getAccessor(), varProvider);
	}
	
	@Override
	public void write(VarPool<CTyp> ioPool, DataProvider provider, ContentWriter dest, CTyp instance) throws IOException{
		var val = get(ioPool, instance);
		if(nullable()){
			if(val == null){
				if(fixed){
					IOUtils.zeroFill(dest, (int)getSizeDescriptor().requireFixed(WordSpace.BYTE));
				}
				return;
			}
		}
		instancePipe.write(provider, dest, val);
	}
	
	private ValueType readNew(VarPool<CTyp> ioPool, DataProvider provider, ContentReader src, CTyp instance, GenericContext genericContext) throws IOException{
		if(nullable()){
			boolean isNull = getIsNull(ioPool, instance);
			if(isNull){
				if(fixed){
					src.skipExact((int)getSizeDescriptor().requireFixed(WordSpace.BYTE));
				}
				return null;
			}
		}
		
		return instancePipe.readNew(provider, src, makeContext(genericContext));
	}
	
	@Override
	public void read(VarPool<CTyp> ioPool, DataProvider provider, ContentReader src, CTyp instance, GenericContext genericContext) throws IOException{
		set(ioPool, instance, readNew(ioPool, provider, src, instance, genericContext));
	}
	
	@Override
	public void skip(VarPool<CTyp> ioPool, DataProvider provider, ContentReader src, CTyp instance, GenericContext genericContext) throws IOException{
		if(src.optionallySkipExact(getSizeDescriptor().getFixed(WordSpace.BYTE))){
			return;
		}
		
		if(nullable()){
			boolean isNull = getIsNull(ioPool, instance);
			if(isNull){
				if(fixed){
					src.skipExact(getSizeDescriptor().requireFixed(WordSpace.BYTE));
				}
				return;
			}
		}
		instancePipe.skip(provider, src, makeContext(genericContext));
	}
	
	public StructPipe<ValueType> getInstancePipe(){
		return instancePipe;
	}
	
	@Override
	public void injectWriteField(CodeBlock body, AccessMap accessMap) throws MalformedJorth{
		injectWriteFieldNullable(body, accessMap, empty -> {
			if(fixed) empty.call(IOUtils.class, "zeroFill", args -> args.get("dest").val(getSizeDescriptor().requireFixed(WordSpace.BYTE)));
		}, writer -> {
			var value = accessMap.temporaryLocalField(getType(), "inlineValue", writer);
			writer.set(value);
			accessMap.getConstant(instancePipe, StructPipe.class, writer);
			writer.call("write", args -> args.get("provider").get("dest").get(value));
		});
	}
	
	@Override
	public void injectReadField(CodeBlock body, AccessMap accessMap) throws MalformedJorth, UnsupportedCodeGenType{
		injectReadFieldNullable(body, accessMap, skip -> {
			if(fixed){
				skip.get("src").call("skipExact", List.of(getSizeDescriptor().requireFixed(WordSpace.BYTE)));
			}
		}, bod -> {
			accessMap.readStruct(instancePipe, bod, arg -> {
				accessMap.getFieldRef(this, arg);
				arg.call("makeContext", a -> a.get("genericContext"));
			});
		});
	}
}
