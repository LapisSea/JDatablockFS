package com.lapissea.dfs.type;

import com.lapissea.dfs.SealedUtil;
import com.lapissea.dfs.Utils;
import com.lapissea.dfs.core.DataProvider;
import com.lapissea.dfs.core.chunk.Chunk;
import com.lapissea.dfs.exceptions.FieldIsNull;
import com.lapissea.dfs.exceptions.MalformedStruct;
import com.lapissea.dfs.exceptions.MissingConstructor;
import com.lapissea.dfs.internal.Access;
import com.lapissea.dfs.internal.Preload;
import com.lapissea.dfs.io.instancepipe.StructPipe;
import com.lapissea.dfs.logging.Log;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.objects.Reference;
import com.lapissea.dfs.type.CompileStructTools.MakeStruct;
import com.lapissea.dfs.type.compilation.BuilderProxyCompiler;
import com.lapissea.dfs.type.compilation.DefInstanceCompiler;
import com.lapissea.dfs.type.compilation.FieldCompiler;
import com.lapissea.dfs.type.compilation.helpers.ProxyBuilder;
import com.lapissea.dfs.type.field.FieldSet;
import com.lapissea.dfs.type.field.IOField;
import com.lapissea.dfs.type.field.IOFieldTools;
import com.lapissea.dfs.type.field.StoragePool;
import com.lapissea.dfs.type.field.VirtualAccessor;
import com.lapissea.dfs.type.field.VirtualAccessor.TypeOff.Primitive;
import com.lapissea.dfs.type.field.VirtualAccessor.TypeOff.Ptr;
import com.lapissea.dfs.type.field.annotations.IOUnmanagedValueInfo;
import com.lapissea.dfs.type.field.fields.RefField;
import com.lapissea.dfs.type.field.fields.reflection.InstanceCollection;
import com.lapissea.dfs.type.string.Doc;
import com.lapissea.dfs.type.string.StringifySettings;
import com.lapissea.dfs.type.string.StringifyState;
import com.lapissea.dfs.type.string.ToStringFormat;
import com.lapissea.dfs.type.string.ToStringFragment;
import com.lapissea.iterableplus.IterablePP;
import com.lapissea.iterableplus.Iters;
import com.lapissea.util.NotImplementedException;
import com.lapissea.util.NotNull;
import com.lapissea.util.Nullable;
import com.lapissea.util.TextUtil;
import com.lapissea.util.UtilL;

import java.io.IOException;
import java.io.Serializable;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.lapissea.dfs.config.GlobalConfig.DEBUG_VALIDATION;
import static com.lapissea.dfs.type.CompileStructTools.compile;
import static com.lapissea.dfs.type.CompileStructTools.getCached;
import static com.lapissea.dfs.type.field.StoragePool.IO;
import static com.lapissea.dfs.type.field.annotations.IONullability.Mode.NOT_NULL;

/**
 * This is a struct. It is the IO version of a {@link Class}.<br/>
 * It contains all the information about a class that is needed to do any IO operation. It is
 * contains information about the fields (explicit and virtual) and has different useful values
 * that are needed by other classes such as {@link StructPipe}. A struct may be initialized
 * asynchronously. The initialization goes through different stages and values will require one of the
 * state to be completed.
 *
 * @param <T> the type of the containing class
 */
public sealed class Struct<T extends IOInstance<T>> extends StagedInit implements RuntimeType<T>{
	
	static{
		//Preload for faster first start
		Preload.preload(DefInstanceCompiler.class);
		Preload.preload(FieldCompiler.class);
	}
	
	public interface FieldRef<T, V> extends Function<T, V>, Serializable{
	
	}
	
	/**
	 * This annotation is not really supposed to be used. It is a workaround for structs that do not have a default constructor and are never
	 * supposed to be created by the struct API. This is used only for the internal {@link Chunk} but it may have its
	 * uses elsewhere
	 */
	@Retention(RetentionPolicy.RUNTIME)
	@Target(ElementType.TYPE)
	public @interface NoDefaultConstructor{ }
	
	/**
	 * This is an unmanaged struct. It is like the regular {@link Struct} but it contains extra information
	 * about unmanaged types.<br/>
	 * Unmanaged struct are types that contain custom low level IO logic. Every unmanaged struct needs to
	 * properly state the data it contains trough things such as {@link IOInstance.Unmanaged.DynamicFields#listDynamicUnmanagedFields}
	 * for fields that may appear or change. For fields that are unchanging {@link IOUnmanagedValueInfo} is preferred.
	 *
	 * @param <T> the type of the containing class
	 */
	public static final class Unmanaged<T extends IOInstance.Unmanaged<T>> extends Struct<T>{
		
		/**
		 * This is a convenience overload of {@link Unmanaged#ofUnmanaged(Class)}
		 *
		 * @param instanceType a type whose raw value should implement {@link IOInstance}
		 * @return an instance of a {@link Struct} or {@link Struct.Unmanaged}
		 */
		public static Unmanaged<?> ofUnknown(@NotNull Type instanceType){
			return ofUnknown(Utils.typeToRaw(instanceType));
		}
		
		/**
		 * An unknown generics version of {@link Unmanaged#ofUnmanaged(Class)}
		 *
		 * @param instanceClass a class that should implement {@link IOInstance}
		 * @return an instance of a {@link Struct} or {@link Struct.Unmanaged}
		 */
		@SuppressWarnings({"unchecked", "rawtypes"})
		public static Unmanaged<?> ofUnknown(@NotNull Class<?> instanceClass){
			Objects.requireNonNull(instanceClass);
			
			if(!IOInstance.isUnmanaged(instanceClass)){
				throw new IllegalArgumentException(instanceClass.getName() + " is not an " + IOInstance.Unmanaged.class.getName());
			}
			
			return ofUnmanaged((Class<? extends IOInstance.Unmanaged>)instanceClass);
		}
		
		/**
		 * This is the unmanaged only version of {@link Struct#of(Class)}
		 *
		 * @param instanceClass a non-null instance of a class that implements {@link IOInstance.Unmanaged}
		 * @return an instance of a {@link Struct.Unmanaged}
		 */
		public static <T extends IOInstance.Unmanaged<T>> Unmanaged<T> ofUnmanaged(Class<T> instanceClass){
			Objects.requireNonNull(instanceClass);
			
			var cached = (Unmanaged<T>)getCached(instanceClass);
			if(cached != null) return cached;
			
			if(!IOInstance.isUnmanaged(instanceClass)){
				throw new ClassCastException(instanceClass.getName() + " is not unmanaged!");
			}
			
			return compile(instanceClass, (MakeStruct<T, Unmanaged<T>>)Unmanaged::new, StagedInit.STATE_NOT_STARTED);
		}
		
		private       NewUnmanaged<T> unmanagedConstructor;
		private final boolean         hasDynamicFields;
		private       FieldSet<T>     unmanagedStaticFields;
		
		private Unmanaged(Class<T> type, int syncStage){
			super(type, syncStage);
			hasDynamicFields = UtilL.instanceOf(getType(), IOInstance.Unmanaged.DynamicFields.class);
		}
		
		public boolean hasDynamicFields(){
			return hasDynamicFields;
		}
		
		public T make(DataProvider provider, Chunk identity, IOType type) throws IOException{
			var ctor = unmanagedConstructor;
			if(ctor == null) ctor = initConstructor();
			var constructor = ctor;
			
			var registry = provider.getUnmanagedRegistry();
			
			return registry.getOrCreate(identity, getType(), type, provider.isReadOnly(), ident -> {
				return constructor.make(provider, ident, type);
			});
		}
		private NewUnmanaged<T> initConstructor(){
			try{
				return unmanagedConstructor = Access.findConstructor(getType(), NewUnmanaged.class, true);
			}catch(IllegalAccessException e){
				throw new RuntimeException("Could not create constructor for " + cleanFullName(), e);
			}
		}
		
		@Deprecated
		@Override
		public NewObj.Instance<T> emptyConstructor(){
			throw new UnsupportedOperationException();
		}
		@Override
		@Deprecated
		public T make(){
			throw new UnsupportedOperationException();
		}
		
		@Override
		protected IterablePP<IOField<T, ?>> fieldsFor(T instance){
			return Iters.concat(super.fieldsFor(instance), instance.listUnmanagedFields());
		}
		
		public FieldSet<T> getUnmanagedStaticFields(){
			var usf = unmanagedStaticFields;
			if(usf == null){
				return unmanagedStaticFields = FieldCompiler.compileStaticUnmanaged(this);
			}
			return usf;
		}
	}
	
	
	/**
	 * This is a convenience overload of {@link Struct#of(Class)}
	 *
	 * @param instanceType a type whose raw value should implement {@link IOInstance}
	 * @return an instance of a {@link Struct} or {@link Struct.Unmanaged}
	 */
	public static Struct<?> ofUnknown(@NotNull Type instanceType){
		return ofUnknown(Utils.typeToRaw(instanceType));
	}
	
	/**
	 * This is a convenience overload for unknown generics version of {@link Struct#of(Class, int)}
	 *
	 * @param instanceClass     a class that should implement {@link IOInstance}
	 * @param minRequestedStage see {@link Struct#of(Class)}
	 * @return an instance of a {@link Struct} or {@link Struct.Unmanaged}
	 */
	@SuppressWarnings({"unchecked", "rawtypes"})
	public static Struct<?> ofUnknown(@NotNull Class<?> instanceClass, int minRequestedStage){
		validateStructType(instanceClass);
		var s = structOfType((Class<? extends IOInstance>)instanceClass, minRequestedStage);
		//Still wait because class may be cached but initialized at a lower stage
		s.waitForState(minRequestedStage);
		return s;
	}
	
	/**
	 * An unknown generics version of {@link Struct#of(Class)}
	 *
	 * @param instanceClass a class that should implement {@link IOInstance}
	 * @return an instance of a {@link Struct} or {@link Struct.Unmanaged}
	 */
	@SuppressWarnings({"unchecked", "rawtypes"})
	public static Struct<?> ofUnknown(@NotNull Class<?> instanceClass){
		validateStructType(instanceClass);
		return of((Class<? extends IOInstance>)instanceClass);
	}
	
	@SuppressWarnings({"unchecked", "rawtypes"})
	public static Optional<Struct<?>> tryOf(@NotNull Class<?> instanceClass){
		if(!IOInstance.isInstance(instanceClass)){
			return Optional.empty();
		}
		if(!IOInstance.Def.isDefinition(instanceClass) && Modifier.isAbstract(instanceClass.getModifiers())){
			return Optional.empty();
		}
		
		var s = structOfType((Class<? extends IOInstance>)instanceClass, STATE_NOT_STARTED);
		return Optional.of(s);
	}
	
	private static void validateStructType(Class<?> instanceClass){
		Objects.requireNonNull(instanceClass);
		
		if(!IOInstance.isInstance(instanceClass)){
			throw new IllegalArgumentException(instanceClass.getName() + " is not an " + IOInstance.class.getSimpleName());
		}
	}
	
	
	/**
	 * <p>
	 * Creates a Struct out of a class that has been provided. <br/>
	 * This class has to implement IOInstance (see {@link IOInstance.Managed},
	 * {@link IOInstance.Unmanaged}, {@link IOInstance.Def}).
	 * </p>
	 * The returning {@link Struct} will be initialized up to the requested stage or more. If the
	 * minRequestedStage is {@link StagedInit#STATE_DONE} then asynchronous logic will not be used
	 * and this struct will be fully initialized in this thread.<br/>
	 * It is not recommended to use this method in a static initializer as it is synchronized by the class
	 * loading lock and may cause decreased startup performance or worse, deadlocks.
	 *
	 * @param instanceClass     a non-null instance of a class that implements {@link IOInstance}
	 * @param minRequestedStage any of the {@link StagedInit#STATE_START}, {@link Struct#STATE_CONCRETE_TYPE},
	 *                          {@link Struct#STATE_FIELD_MAKE}, {@link Struct#STATE_INIT_FIELDS}, {@link StagedInit#STATE_DONE}
	 * @return an instance of a {@link Struct} or {@link Struct.Unmanaged}
	 */
	public static <T extends IOInstance<T>> Struct<T> of(Class<T> instanceClass, int minRequestedStage){
		try{
			var s = structOfType(instanceClass, minRequestedStage);
			//Still wait because class may be cached but initialized at a lower stage
			s.waitForState(minRequestedStage);
			return s;
		}catch(Throwable e){
			throw Utils.interceptClInit(e);
		}
	}
	
	/**
	 * <p>
	 * Creates a Struct out of a class that has been provided. <br/>
	 * This class has to implement IOInstance (see {@link IOInstance.Managed},
	 * {@link IOInstance.Unmanaged}, {@link IOInstance.Def}).
	 * </p>
	 * <br/>
	 * <p>
	 * The struct is always reused and will not need to initialize on subsequent of calls.<br/>
	 * The struct may be initialized asynchronously to minimize the time in this
	 * function. If the struct is used while it is still initializing it may cause
	 * a blocking operation. This greatly improves the time needed to initialize
	 * everything but could cause odd performance on first run.<br/>
	 * </p>
	 *
	 * @param instanceClass a non-null instance of a class that implements {@link IOInstance}
	 * @return an instance of a {@link Struct} or {@link Struct.Unmanaged}
	 */
	public static <T extends IOInstance<T>> Struct<T> of(@NotNull Class<T> instanceClass){
		try{
			return structOfType(instanceClass, STATE_NOT_STARTED);
		}catch(Throwable e){
			throw Utils.interceptClInit(e);
		}
	}
	
	@SuppressWarnings("unchecked")
	private static <T extends IOInstance<T>> Struct<T> structOfType(Class<T> instanceClass, int syncStage){
		Objects.requireNonNull(instanceClass);
		
		var cached = getCached(instanceClass);
		if(cached != null) return cached;
		
		validateStructType(instanceClass);
		
		if(IOInstance.isUnmanaged(instanceClass)){
			return (Struct<T>)Unmanaged.ofUnknown(instanceClass);
		}
		
		return compile(instanceClass, (MakeStruct<T, Struct<T>>)Struct::new, syncStage);
	}
	
	public record FieldStruct<T extends IOInstance<T>>
		(IOField<T, ?> field, Struct<?> struct){
		public FieldStruct{
			if(field.getType() != struct.getType()){
				throw new IllegalArgumentException(field.getType().getName() + " != " + struct.getType().getName());
			}
		}
	}
	
	private final Class<T> type;
	private       Class<T> concreteType;
	private       boolean  isDefinition;
	
	private FieldSet<T> fields;
	private FieldSet<T> realFields;
	private FieldSet<T> cloneFields;
	
	private List<FieldStruct<T>> nullContainInstances;
	
	short[] poolObjectsSize;
	short[] poolPrimitivesSize;
	private boolean[] hasPools;
	
	private boolean canHavePointers;
	private boolean needsBuilderObj;
	private byte    invalidInitialNulls = -1;
	
	private NewObj.Instance<T> emptyConstructor;
	private int                emptyConstructorCounter;
	
	private Map<FieldSet<T>, Struct<T>> partialCache;
	
	private Struct<ProxyBuilder<T>> builderObjType;
	private MethodHandle            argsCtorCache;
	
	private int hash = -1;
	
	public static final int STATE_CONCRETE_TYPE = 1, STATE_FIELD_MAKE = 2, STATE_INIT_FIELDS = 3;
	
	private Struct(Class<T> type, int syncStage){
		this.type = Objects.requireNonNull(type);
		init(syncStage, runStage -> {
			switch(runStage){
				case STATE_CONCRETE_TYPE -> {
					if(DEBUG_VALIDATION){
						debugStart();
					}
					calcHash();
					
					var idef = isDefinition = IOInstance.Def.isDefinition(type);
					if(idef){
						concreteType = DefInstanceCompiler.getImpl(type);
					}else concreteType = type;
				}
				case STATE_FIELD_MAKE -> {
					fields = FieldCompiler.compile(this);
					needsBuilderObj = fields.anyMatches(IOField::isReadOnly);
				}
				case STATE_INIT_FIELDS -> {
					for(var field : fields){
						try{
							field.init(fields);
							Objects.requireNonNull(field.getSizeDescriptor(), "Descriptor was not inited");
						}catch(Throwable e){
							throw new RuntimeException("Failed to init " + field, e);
						}
					}
					
				}
				case STATE_DONE -> {
					poolObjectsSize = calcPoolObjectsSize();
					poolPrimitivesSize = calcPoolPrimitivesSize();
					hasPools = calcHasPools();
					canHavePointers = calcCanHavePointers();
					
					if(canHaveDefaultConstructor()){
						findEmptyConstructor(false);
						
						if(needsBuilderObj){
							validateToBuildObj();
						}
					}
				}
				default -> throw new NotImplementedException();
			}
		}, null);
	}
	
	private void debugStart(){
		if(getType().getAnnotation(StructPipe.Special.class) instanceof StructPipe.Special special){
			var delay = special.debugStructDelay();
			if(delay>0) UtilL.sleep(delay);
		}
	}
	
	
	@Override
	protected IterablePP<StateInfo> listStates(){
		return Iters.concat(
			super.listStates(),
			Iters.of(
				new StateInfo(STATE_CONCRETE_TYPE, "CONCRETE_TYPE"),
				new StateInfo(STATE_FIELD_MAKE, "FIELD_MAKE"),
				new StateInfo(STATE_INIT_FIELDS, "INIT_FIELDS")
			)
		);
	}
	
	private IterablePP<VirtualAccessor<T>> virtualAccessorStream(){
		return getFields().flatOptionals(t -> t.getVirtual(null));
	}
	
	private short[] calcPoolObjectsSize(){
		var vPools = virtualAccessorStream().filter(a -> a.typeOff instanceof Ptr)
		                                    .mapToInt(a -> a.getStoragePool().ordinal()).toArray();
		if(vPools.length == 0) return null;
		var poolPointerSizes = new short[StoragePool.values().length];
		for(var vPoolIndex : vPools){
			if(poolPointerSizes[vPoolIndex] == Short.MAX_VALUE)
				throw new OutOfMemoryError("Too many fields that need " + StoragePool.values()[vPoolIndex] + " pool");
			poolPointerSizes[vPoolIndex]++;
		}
		return poolPointerSizes;
	}
	
	private short[] calcPoolPrimitivesSize(){
		var vPools = virtualAccessorStream().filter(a -> a.typeOff instanceof Primitive)
		                                    .collect(Collectors.groupingBy(VirtualAccessor::getStoragePool));
		if(vPools.isEmpty()) return null;
		var poolSizes = new short[StoragePool.values().length];
		for(Map.Entry<StoragePool, List<VirtualAccessor<T>>> e : vPools.entrySet()){
			var siz = Iters.from(e.getValue())
			               .mapToInt(a -> ((Primitive)a.typeOff).size)
			               .sum();
			if(siz>Short.MAX_VALUE) throw new OutOfMemoryError();
			poolSizes[e.getKey().ordinal()] = (short)siz;
		}
		return poolSizes;
	}
	
	private boolean[] calcHasPools(){
		if(poolObjectsSize == null && poolPrimitivesSize == null){
			return null;
		}
		var b = new boolean[poolObjectsSize == null? poolPrimitivesSize.length : poolObjectsSize.length];
		for(int i = 0; i<b.length; i++){
			boolean p = poolObjectsSize != null && poolObjectsSize[i]>0;
			boolean n = poolPrimitivesSize != null && poolPrimitivesSize[i]>0;
			
			b[i] = p || n;
		}
		
		return b;
	}
	
	private boolean calcCanHavePointers(){
		IterablePP<IOField<T, ?>> fields;
		if(this instanceof Struct.Unmanaged<?> u){
			if(u.hasDynamicFields()) return true;
			//noinspection unchecked
			fields = Iters.concat(getFields(), (FieldSet<T>)u.getUnmanagedStaticFields());
		}else{
			fields = getFields().iter();
		}
		return fields.anyMatch(f -> {
			var acc = f.getAccessor();
			if(acc == null) return true;
			
			if(IOFieldTools.isGeneric(acc)) return true;
			if(f instanceof RefField) return true;
			// A collection of instances may hold pointers in elements but asking the element type could wait on its
			// initialization, this is a deadlock problem
			// TODO: reproduce this and see how to solve it to get a more accurate plan
			if(f instanceof InstanceCollection.InlineField<?, ?, ?>) return true;
			
			if(acc.getType() == ChunkPointer.class) return true;
			if(acc.getType() == Reference.class) return true;
			
			return instanceTypeCanHavePointers(acc.getType());
		});
	}
	
	private boolean instanceTypeCanHavePointers(Class<?> type){
		if(!IOInstance.isInstanceOrSealed(type)) return false;
		if(!SealedUtil.isSealedCached(type) && !IOInstance.isManaged(type)) return true;
		var uni = SealedUtil.getSealedUniverse(type, false)
		                    .filter(IOInstance::isInstance)
		                    .filter(u -> u.universe().contains(this.getType()));
		if(uni.isPresent()){
			for(var typ : uni.get().universe()){
				if(typ == this.getType()) continue;
				if(Struct.canUnknownHavePointers(typ)){
					return true;
				}
			}
			return false;
		}
		
		return Struct.canUnknownHavePointers(type);
	}
	
	public String cleanName()    { return stripDef(getType().getSimpleName()); }
	public String cleanFullName(){ return stripDef(getFullName()); }
	private String stripDef(String name){
		if(UtilL.instanceOf(getType(), IOInstance.Def.class)){
			var index = name.indexOf(IOInstance.Def.IMPL_COMPLETION_POSTFIX);
			if(index != -1){
				name = name.substring(0, index);
			}
			name = IOInstance.Def.IMPL_PATTERN_CHECK.matcher(name).replaceFirst("");
		}
		return name;
	}
	
	@Override
	public String toShortString(){
		return cleanName();
	}
	
	@Override
	public String toString(){
		var name = cleanName();
		var sj   = new StringJoiner(", ", name + "{", "}");
		if(this instanceof Struct.Unmanaged){
			sj.add("Unmanaged");
		}
		var e = getErr();
		if(e != null){
			var msg = e.getLocalizedMessage();
			sj.add("INVALID: " + (msg == null? e.getClass().getSimpleName() : msg));
		}
		var state = getInitializationState();
		if(state != STATE_DONE){
			if(e == null) sj.add("init-state: " + stateToString(state));
		}
		if(state>=STATE_FIELD_MAKE){
			var fields  = getFields();
			var dynamic = this instanceof Struct.Unmanaged<?> u && u.hasDynamicFields();
			sj.add((dynamic? "+" : "") + fields.size() + " " + TextUtil.plural("field", fields.size() + (dynamic? 10 : 0)));
		}
		
		return sj.toString();
	}
	
	@Override
	public Class<T> getType(){
		return type;
	}
	public Class<T> getConcreteType(){
		if(concreteType == null) resolveConcrete();
		return concreteType;
	}
	
	private void resolveConcrete(){
		var idef = isDefinition = IOInstance.Def.isDefinition(type);
		if(idef){
			waitForState(STATE_CONCRETE_TYPE);
		}else{
			concreteType = type;
		}
	}
	
	public String getFullName(){
		return type.getName();
	}
	
	public FieldSet<T> getRealFields(){
		var f = realFields;
		return f == null? realFields = calcRealFields() : f;
	}
	private FieldSet<T> calcRealFields(){
		var fields     = getFields();
		var realFields = FieldSet.of(tryOrderFields(fields.filtered(e -> !e.isVirtual(IO))));
		if(realFields.equals(fields)) return fields;
		return realFields;
	}
	
	public FieldSet<T> getCloneFields(){
		var f = cloneFields;
		return f == null? cloneFields = calcCloneFields() : f;
	}
	private FieldSet<T> calcCloneFields(){
		return FieldSet.of(getFields().filtered(f -> {
			if(f.typeFlag(IOField.PRIMITIVE_OR_ENUM_FLAG) || f.isVirtual(IO) || f.getType() == ChunkPointer.class) return false;
			var acc = f.getAccessor();
			if(acc != null){
				var typ = acc.getType();
				return !FieldCompiler.getWrapperTypes().contains(typ);
			}
			return true;
		}));
	}
	
	public List<FieldStruct<T>> getNullContainInstances(){
		var f = nullContainInstances;
		return f == null? nullContainInstances = calcNullContainInstances() : f;
	}
	private List<FieldStruct<T>> calcNullContainInstances(){
		return getRealFields()
			       .flatOptionals(f -> Struct.tryOf(f.getType())
			                                 .filter(struct -> !struct.getRealFields().onlyRefs().isEmpty())
			                                 .map(s -> new FieldStruct<>(f, s)))
			       .toList();
	}
	
	public FieldSet<T> getFields(){
		waitForState(STATE_FIELD_MAKE);
		return Objects.requireNonNull(fields);
	}
	
	public static boolean canUnknownHavePointers(@NotNull Class<?> instanceClass){
		if(SealedUtil.isSealedCached(instanceClass)){
			var uni = SealedUtil.getSealedUniverse(instanceClass, false);
			return uni.flatMap(SealedUtil.SealedInstanceUniverse::ofUnknown)
			          .map(SealedUtil.SealedInstanceUniverse::calcCanHavePointers)
			          .orElse(true);
		}
		var s = ofUnknown(instanceClass, STATE_DONE);
		return s.getCanHavePointers();
	}
	
	@Override
	public boolean getCanHavePointers(){
		waitForStateDone();
		return canHavePointers;
	}
	
	private sealed interface ToStrType<T>{
		record Default<T extends IOInstance<T>>() implements ToStrType<T>{ }
		
		record Format<T extends IOInstance<T>>(IOInstance.StrFormat format, IterablePP<IOField<T, ?>> fields) implements ToStrType<T>{ }
		
		record Custom<T extends IOInstance<T>>(ToStringFragment format) implements ToStrType<T>{ }
	}
	
	private ToStrType<T> toStrType;
	
	private ToStrType<T> computeToStr(){
		
		var custom = getType().getAnnotation(IOInstance.StrFormat.Custom.class);
		if(custom != null){
			var names = generatedFields().toModSet(IOField::getName);
			return new ToStrType.Custom<>(ToStringFormat.parse(custom.value(), names));
		}
		
		var form = getType().getAnnotation(IOInstance.StrFormat.class);
		if(form != null){
			var generatedFields = generatedFields();
			var filter          = Set.of(form.filter());
			if(!filter.isEmpty()){
				generatedFields = generatedFields.filter(n -> filter.contains(n.getName()));
			}
			return new ToStrType.Format<>(form, generatedFields.bake());
		}
		
		return new ToStrType.Default<>();
	}
	private IterablePP<IOField<T, ?>> tryOrderFields(IterablePP<IOField<T, ?>> generatedFields){
		return IOFieldTools.tryGetOrImplyOrder(this).<IterablePP<IOField<T, ?>>>map(order -> {
			var names = order.value();
			if(Iters.from(names).hasDuplicates()){
				throw new IllegalArgumentException("Duplicate order names present");
			}
			var fs = FieldSet.of(generatedFields);
			if(fs.size() != names.length){
				throw new IllegalArgumentException(Log.fmt(
					"""
						All fields in order should be defined for {}#red!
							Fields: {}#yellow
							Order:  {}#red""",
					getType().getName(),
					Iters.concat(
						fs.mapped(IOField::getName).sortedBy(s -> {
							var i = Arrays.asList(names).indexOf(s);
							return i == -1? Integer.MAX_VALUE : i;
						})
					),
					names
				));
			}
			return Iters.from(names).map(fs::requireByName);
		}).orElse(generatedFields);
	}
	
	public String instanceToString(T instance, boolean doShort){
		return instanceToString(allocVirtualVarPool(IO), instance, doShort);
	}
	public String instanceToString(VarPool<T> ioPool, T instance, boolean doShort){
		return instanceToString(ioPool, instance, StringifySettings.ofDoShort(doShort));
	}
	public String instanceToString(T instance, StringifySettings settings){
		return instanceToString(allocVirtualVarPool(IO), instance, settings);
	}
	public String instanceToString(VarPool<T> ioPool, T instance, StringifySettings settings){
		return instanceToDoc(ioPool, instance, settings).render(settings.width());
	}
	
	public String instanceToString(T instance, StringifySettings settings, int width){
		return instanceToString(allocVirtualVarPool(IO), instance, settings, width);
	}
	public String instanceToString(VarPool<T> ioPool, T instance, StringifySettings settings, int width){
		return instanceToDoc(ioPool, instance, settings.withWidth(width)).render(width);
	}
	
	public Doc instanceToDoc(T instance, StringifySettings settings){
		return instanceToDoc(allocVirtualVarPool(IO), instance, settings);
	}
	public Doc instanceToDoc(VarPool<T> ioPool, T instance, StringifySettings settings){
		if(toStrType == null) toStrType = computeToStr();
		return switch(toStrType){
			case ToStrType.Default<T> f -> structToDoc(ioPool, instance, settings, fieldsFor(instance));
			case ToStrType.Format<T> fmt -> {
				var format = fmt.format;
				var curly  = format.curly();
				var sett   = new StringifySettings(settings.doShort(), format.name(), format.fNames(), curly? "{" : "", curly? "}" : "", settings.fieldValueSeparator(), ", ", settings.width(), settings.flatCollectionLimit(), settings.repeatThreshold(), settings.maxCollectionPrint());
				yield structToDoc(ioPool, instance, sett, fmt.fields);
			}
			case ToStrType.Custom<T> f -> fragmentToDoc(ioPool, instance, settings, f.format);
		};
	}
	
	protected IterablePP<IOField<T, ?>> fieldsFor(T instance){
		try{
			return generatedFields();
		}catch(Throwable e){
			return getFields().filtered(f -> !f.typeFlag(IOField.HAS_GENERATED_NAME_FLAG));
		}
	}
	
	private IterablePP<IOField<T, ?>> generatedFieldsCache;
	protected IterablePP<IOField<T, ?>> generatedFields(){
		var c = generatedFieldsCache;
		if(c == null) c = generatedFieldsCompute();
		return c;
	}
	private IterablePP<IOField<T, ?>> generatedFieldsCompute(){
		var fs = getFields().filtered(f -> !f.typeFlag(IOField.HAS_GENERATED_NAME_FLAG));
		return generatedFieldsCache = tryOrderFields(fs).bake();
	}
	
	private Doc structToDoc(VarPool<T> ioPool, T instance, StringifySettings settings, IterablePP<IOField<T, ?>> fields){
		if(!StringifyState.enter()) return Doc.text("...");
		try{
			String prefix = settings.start();
			String name   = null;
			if(settings.showName()){
				name = cleanName();
				if(Modifier.isStatic(getType().getModifiers())){
					var index = name.lastIndexOf('$');
					if(index != -1) name = name.substring(index + 1);
				}
				prefix = name + prefix;
			}
			
			var fieldDocs = new ArrayList<Doc>();
			for(var field : fields){
				var doc = fieldToDoc(ioPool, instance, field, settings);
				if(doc != null) fieldDocs.add(doc);
			}
			
			if(fieldDocs.isEmpty()){
				if(settings.showName()) return Doc.text(name);
				return Doc.text(prefix + settings.end());
			}
			
			var body = Doc.join(Doc.concat(Doc.text(","), Doc.line()), fieldDocs);
			return Doc.group(Doc.concat(
				Doc.text(prefix),
				Doc.nest(Doc.concat(Doc.softLine(), body)),
				Doc.softLine(),
				Doc.text(settings.end())
			));
		}finally{
			StringifyState.exit();
		}
	}
	
	private Doc fieldToDoc(VarPool<T> ioPool, T instance, IOField<T, ?> field, StringifySettings settings){
		if(SupportedPrimitive.get(field.getType()).orElse(null) == SupportedPrimitive.BOOLEAN){
			Boolean val;
			try{
				val = (Boolean)field.get(ioPool, instance);
			}catch(Throwable e){
				val = null;
			}
			if(val != null) return val? Doc.text(field.getName()) : null;
		}
		
		Optional<Doc> valStr;
		try{
			if(field.getNullability() == NOT_NULL && field.isNull(ioPool, instance)){
				valStr = Optional.of(Doc.text(IOFieldTools.UNINITIALIZED_FIELD_SIGN));
			}else{
				valStr = field.instanceToDoc(ioPool, instance, settings.withShowName(false));
			}
		}catch(Throwable e){
			//Tried to get excluded field
			if(IOInstance.Def.isDefinitionImplementation(getType()) && e instanceof UnsupportedOperationException){
				valStr = Optional.empty();
			}else{
				valStr = Optional.of(Doc.text(IOFieldTools.corruptedGet(e)));
			}
		}
		
		if(valStr.isEmpty()) return null;
		var valueDoc = valStr.get();
		if(!settings.showFieldNames()) return valueDoc;
		return Doc.concat(Doc.text(field.getName()), Doc.text(settings.fieldValueSeparator()), valueDoc);
	}
	
	private Doc fragmentToDoc(VarPool<T> ioPool, T instance, StringifySettings settings, ToStringFragment format){
		return switch(format){
			case ToStringFragment.Concat frag -> {
				var parts = new ArrayList<Doc>(frag.fragments().size());
				for(var fragment : frag.fragments()){
					parts.add(fragmentToDoc(ioPool, instance, settings, fragment));
				}
				yield Doc.concat(parts.toArray(Doc[]::new));
			}
			case ToStringFragment.FieldValue frag -> {
				var f = getFields().requireByName(frag.name());
				
				Optional<Doc> doc;
				try{
					doc = f.instanceToDoc(ioPool, instance, settings);
				}catch(FieldIsNull e){
					doc = Optional.of(Doc.text("null"));
				}
				if(doc.isPresent()) yield doc.get();
				try{
					var v = f.get(ioPool, instance);
					yield Doc.text(settings.doShort()? TextUtil.toShortString(v) : TextUtil.toString(v));
				}catch(Throwable e){
					yield Doc.text(IOFieldTools.corruptedGet(e));
				}
			}
			case ToStringFragment.Literal frag -> Doc.text(frag.value());
			case ToStringFragment.NOOP ignore -> Doc.empty();
			case ToStringFragment.OptionalBlock frag -> {
				if(settings.doShort()) yield Doc.empty();
				yield fragmentToDoc(ioPool, instance, settings, frag.content());
			}
			case ToStringFragment.SpecialValue frag -> switch(frag.value()){
				case CLASS_NAME -> Doc.text(cleanName());
			};
		};
	}
	
	private static final int CONSTRUCTOR_OPT_THRESHOLD = 100;
	
	@Override
	public NewObj.Instance<T> emptyConstructor(){
		var ctor = emptyConstructor;
		if(ctor == null){
			return findEmptyConstructor(false);
		}
		var cnt = emptyConstructorCounter;
		if(cnt<CONSTRUCTOR_OPT_THRESHOLD) incConstructorOpt(cnt);
		return ctor;
	}
	private void incConstructorOpt(int cnt){
		cnt++;
		emptyConstructorCounter = cnt;
		if(cnt == CONSTRUCTOR_OPT_THRESHOLD){
			findEmptyConstructor(true);
		}
	}
	
	private static Class<?>[] NEW_OBJ_INST_ARGS;
	
	private NewObj.Instance<T> findEmptyConstructor(boolean optimized){
		if(getType().isAnnotationPresent(NoDefaultConstructor.class)){
			throw new UnsupportedOperationException("NoDefaultConstructor is present for: " + this);
		}
		if(this instanceof Struct.Unmanaged){
			throw new UnsupportedOperationException("Unmanaged instances can not have default constructor: " + this);
		}
		if(NEW_OBJ_INST_ARGS == null) NEW_OBJ_INST_ARGS = Access.getArgs(NewObj.Instance.class);
		
		NewObj.Instance<T> ctor;
		try{
			ctor = Access.findConstructorArgs(getConcreteType(), NewObj.Instance.class, optimized, NEW_OBJ_INST_ARGS);
		}catch(IllegalAccessException e){
			if(emptyConstructor != null){
				if(optimized) Log.warn("Warning! Could not create optimized constructor for: {}#red! Cause:\n{}", cleanFullName(), e);
				return emptyConstructor;
			}
			if(!optimized) throw new RuntimeException("Constructor could not be created!", e);
			try{
				ctor = Access.findConstructorArgs(getConcreteType(), NewObj.Instance.class, false, NEW_OBJ_INST_ARGS);
			}catch(IllegalAccessException ex){
				throw new RuntimeException("Constructor could not be created!", ex);
			}
		}catch(MissingConstructor e){
			if(needsBuilderObj()){
				throw new UnsupportedOperationException(Log.fmt("Final field types may not have a default constructor: {}#red", this), e);
			}
			throw e;
		}
		Objects.requireNonNull(ctor);
		
		if(!optimized){
			var ctorBase = ctor;
			ctor = new NewObj.Instance<>(){
				private boolean checked;
				@Override
				public T make(){
					var a = ctorBase.make();
					if(!checked) check(a);
					return a;
				}
				private void check(T a){
					if(getRealFields().allMatches(IOField::isReadOnly)){
						checked = true;
						return;
					}
					var b = ctorBase.make();
					if(a == b){
						throw new IllegalStateException(Log.fmt("Constructor should never return the same object: {}#red", cleanFullName()));
					}
					checked = true;
				}
			};
		}
		
		return emptyConstructor = ctor;
	}
	public boolean canHaveDefaultConstructor(){
		return !needsBuilderObj() &&
		       !(this instanceof Struct.Unmanaged) &&
		       !getType().isAnnotationPresent(NoDefaultConstructor.class);
	}
	
	public boolean hasInvalidInitialNulls(){
		var iin = invalidInitialNulls;
		if(iin == -1) iin = calcHasInvalidInitialNulls();
		return iin == 1;
	}
	private byte calcHasInvalidInitialNulls(){
		if(this instanceof Unmanaged){
			return invalidInitialNulls = 0;
		}
		
		waitForState(STATE_INIT_FIELDS);
		
		var nonNullables = fields.unpackedStream().filter(IOField::isNonNullable);
		if(nonNullables.isEmpty()) return invalidInitialNulls = 0;
		var obj          = make();
		var pool         = allocVirtualVarPool(IO);
		var invalidNulls = nonNullables.filter(f -> f.isNull(pool, obj));
		invalidNulls.filter(IOField::isReadOnly).joinAsOptionalStr(", ").ifPresent(errFields -> {
			throw new MalformedStruct("fmt", "The following fields from {}#red are not allowed to be null: {}#red", this, errFields);
		});
		return invalidInitialNulls = (byte)(invalidNulls.hasAny()? 1 : 0);
	}
	
	@Nullable
	public final VarPool<T> allocVirtualVarPool(StoragePool pool){
		if(needsPool(pool)){
			return new VarPool.GeneralVarArray<>(this, pool);
		}
		return null;
	}
	
	public final boolean needsPool(StoragePool pool){
		waitForStateDone();
		return hasPools != null && hasPools[pool.ordinal()];
	}
	
	public GenericContext describeGenerics(IOType def, IOTypeDB db){
		return GenericContext.of(getType(), def.generic(db));
	}
	
	@Override
	public boolean equals(Object o){
		return this == o ||
		       o instanceof Struct<?> that &&
		       equals(that);
	}
	
	public boolean equals(Struct<?> o){
		return this == o ||
		       o != null &&
		       type.equals(o.type);
	}
	
	@Override
	public int hashCode(){
		if(hash == -1) calcHash();
		return hash;
	}
	private void calcHash(){
		var h = getFullName().hashCode();
		hash = h == -1? 0 : h;
	}
	
	public boolean isDefinition(){
		waitForState(STATE_CONCRETE_TYPE);
		return isDefinition;
	}
	
	public boolean needsBuilderObj(){
		waitForState(STATE_FIELD_MAKE);
		return needsBuilderObj;
	}
	public Struct<ProxyBuilder<T>> getBuilderObjType(boolean now){
		var typ = builderObjType;
		if(typ == null) typ = createBuilderObjType(now);
		return typ;
	}
	private Struct<ProxyBuilder<T>> createBuilderObjType(boolean now){
		if(!needsBuilderObj()) throw new UnsupportedOperationException();
		validateToBuildObj();
		Class<ProxyBuilder<T>> cls;
		try{
			cls = BuilderProxyCompiler.getProxy(this);
		}catch(IllegalAccessException e){
			throw new RuntimeException("Could not create proxy for: " + this, e);
		}
		var typ = now? Struct.of(cls, STATE_DONE) : Struct.of(cls);
		
		if(DEBUG_VALIDATION){
			var cf1 = getCloneFields();
			var cf2 = typ.getCloneFields();
			if(Iters.zip(cf1, cf2).anyMatch(e -> !e.getKey().getName().equals(e.getValue().getName()))){
				throw new MalformedStruct("Clone fields do not match for proxy!\n" + cf1 + "\n" + cf2);
			}
		}
		
		return builderObjType = typ;
	}
	
	private void validateToBuildObj(){
		var types = getRealFields()
			            .mapped(IOField::getType)
			            .toArray(Class[]::new);
		try{
			getConcreteType().getConstructor(types);
		}catch(NoSuchMethodException e){
			throw new MalformedStruct(
				"fmt", e,
				"Type {}#red contains read only fields but has no constructor containing all fields.\n" +
				"  Required fields: {}#red", getConcreteType().getTypeName(), fields.mapped(e1 -> e1.getType().getTypeName()).joinAsStr(", "));
		}
	}
	
	@SuppressWarnings({"unchecked", "rawtypes"})
	public Struct<T> partialImplementation(FieldSet<T> fields){
		synchronized(this){
			if(partialCache == null) partialCache = Collections.synchronizedMap(new HashMap<>());
		}
		
		//synchronized get put pattern because makeimpl is thread safe
		var cached = partialCache.get(fields);
		if(cached != null) return cached;
		
		var impl = makeImpl((FieldSet)fields);
		partialCache.put(fields, impl);
		
		return impl;
	}
	
	@SuppressWarnings({"unchecked"})
	private <E extends IOInstance.Def<E>> Struct<E> makeImpl(FieldSet<E> f){
		if(!isDefinition()){
			throw new UnsupportedOperationException();
		}
		var typ   = (Class<E>)this.getType();
		var names = Iters.from(f).toSet(IOField::getName);
		var impl  = IOInstance.Def.partialImplementation(typ, names);
		return Struct.of(impl);
	}
	
	T immutableDeepClone(T toCopy){
		FieldSet<T> fields = getRealFields();
		Object[]    values = new Object[fields.size()];
		for(int i = 0; i<fields.size(); i++){
			values[i] = makeCopyValue(toCopy, fields.get(i));
		}
		return constructFromFields(values);
	}
	
	@SuppressWarnings("unchecked")
	T constructFromFields(Object[] values){
		var    ctor = fieldsConstructor();
		Object instance;
		try{
			instance = ctor.invokeExact(values);
		}catch(Throwable e){
			throw new RuntimeException(Log.fmt("Failed to construct {}#red from its fields", this), e);
		}
		return (T)instance;
	}
	
	/**
	 * @return a constructor taking every real field in field order, spread from an {@code Object[]}
	 */
	private MethodHandle fieldsConstructor(){
		var ctor = argsCtorCache;
		if(ctor != null) return ctor;
		
		var concrete = getConcreteType();
		var types    = getRealFields().mapped(IOField::getType).toArray(Class[]::new);
		try{
			var reflected = concrete.getDeclaredConstructor(types);
			var mode      = Modifier.isPrivate(reflected.getModifiers())? Access.Mode.PRIVATE : Access.Mode.PACKAGE;
			ctor = Access.findAccess(concrete, mode).unreflect(reflected);
		}catch(NoSuchMethodException e){
			throw new MalformedStruct("fmt", "{}#red has final fields but no constructor taking all fields in order: {}#red", this, Arrays.toString(types));
		}catch(IllegalAccessException e){
			throw new RuntimeException(Log.fmt("No access to the field constructor of {}#red", this), e);
		}
		
		ctor = ctor.asSpreader(Object[].class, types.length)
		           .asType(MethodType.methodType(Object.class, Object[].class));
		return argsCtorCache = ctor;
	}
	
	@SuppressWarnings("unchecked")
	static <T extends IOInstance<T>, V> V makeCopyValue(T toCopyFrom, IOField<T, V> field){
		
		var acc = field.getAccessor();
		var typ = acc.getType();
		if(typ.isArray()){
			var arrField = (IOField<T, Object[]>)field;
			
			var arr = arrField.get(null, toCopyFrom);
			if(arr == null || arr.length == 0) return (V)arr;
			
			arr = arr.clone();
			
			if(IOInstance.isInstance(typ.componentType())){
				var iArr = (IOInstance<?>[])arr;
				for(int i = 0; i<iArr.length; i++){
					var el = iArr[i];
					iArr[i] = el.clone();
				}
			}
			return (V)arr;
		}
		var oVal = field.get(null, toCopyFrom);
		if(oVal == null) return null;
		
		if(!IOInstance.isInstance(typ)) return oVal;
		if(IOInstance.isUnmanaged(typ)) return oVal;
		var val = (IOInstance<?>)oVal;
		return (V)val.clone();
	}
}
