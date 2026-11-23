package com.lapissea.dfs.type.compilation;

import com.lapissea.dfs.config.ConfigDefs;
import com.lapissea.dfs.internal.Access;
import com.lapissea.dfs.logging.Log;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.Struct;
import com.lapissea.dfs.type.field.annotations.IOValue;
import com.lapissea.iterableplus.Iters;
import com.lapissea.jorth.BytecodeUtils;
import com.lapissea.jorth.ClassDefinition;
import com.lapissea.jorth.exceptions.MalformedJorth;
import com.lapissea.jorth.lang.ClassName;
import com.lapissea.jorth.lang.type.GenericType;
import com.lapissea.jorth.lang.type.Visibility;
import com.lapissea.util.TextUtil;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

public final class WrapperStructs{
	
	public abstract static class Wrapper<T> extends IOInstance.Managed<Wrapper<T>>{
		public abstract T get();
	}
	
	public record WrapperRes<T>(Struct<Wrapper<T>> struct, Function<T, Wrapper<T>> constructor){ }
	
	private static final ConcurrentHashMap<Class<?>, WrapperRes<?>> WRAPPER_STRUCT_CACHE = new ConcurrentHashMap<>();
	private static final Function<Class<?>, WrapperRes<?>>          generateWrapper      = WrapperStructs::generateWrapper;
	
	private static final ClassValue<Optional<Class<?>>> STORED_AS = new ClassValue<>(){
		@Override
		protected Optional<Class<?>> computeValue(Class<?> type){
			var wrappers = FieldCompiler.getWrapperTypes();
			if(wrappers.contains(type)) return Optional.of(type);
			return Iters.from(wrappers).filter(w -> !Modifier.isFinal(w.getModifiers()) && w.isAssignableFrom(type)).findFirst();
		}
	};
	
	public static <T> boolean isWrapperType(Class<T> type){
		return FieldCompiler.getWrapperTypes().contains(type);
	}
	
	public static Class<?> storedWrapperType(Class<?> type){
		return STORED_AS.get(type).orElse(null);
	}
	
	public static <T> WrapperRes<T> getWrapperStruct(Class<T> type){
		var wrapperType = storedWrapperType(type);
		if(wrapperType == null){
			return null;
		}
		try{
			//noinspection unchecked
			return (WrapperRes<T>)WRAPPER_STRUCT_CACHE.computeIfAbsent(wrapperType, generateWrapper);
		}catch(Throwable e){
			throw new RuntimeException("Failed to generate wrapper for type: " + type.getTypeName(), e);
		}
	}
	
	private static <T> WrapperRes<T> generateWrapper(Class<T> type){
		ConfigDefs.CompLogLevel.SMALL.log("Generated wrapper for {}#purple", type.getTypeName());
		var typeName  = makeTypeName(type);
		var className = WrapperStructs.class.getPackageName() + "." + Wrapper.class.getSimpleName() + "€" + typeName;
		try{
			var cw    = new ClassDefinition(FieldCompiler.class.getClassLoader());
			var cType = ClassName.dotted(className);
			
			cw.name(cType).extendsType(GenericType.of(Wrapper.class).withArgs(cType))
			  .finalAcc();
			
			var val = cw.field(type, "val").annotation(IOValue.class).visibility(Visibility.PRIVATE);
			cw.instanceInit().body().callSuperAutoPass();
			
			cw.instanceInit()
			  .arg(type, "val")
			  .body()
			  .callSuper(e -> { })
			  .get("val")
			  .setThis(val);
			
			cw.function("get")
			  .returns(Object.class)
			  .body()
			  .getThis(val);
			
			cw.function("toString").override()
			  .body()
			  .newObj(StringBuilder.class)
			  .call("append", List.of("WrapperOf€" + type.getSimpleName() + "{"))
			  .call("append", args -> args.call(TextUtil.class, "toString", a -> a.getThis(val)))
			  .call("append", List.of("}"))
			  .call("toString");
			
			var file = cw.getClassFile();
			
			var lookup = MethodHandles.privateLookupIn(WrapperStructs.class, MethodHandles.lookup());
			try{
				//noinspection unchecked
				var wrapper = (Class<Wrapper<T>>)lookup.defineClass(file);
				
				var struct = Struct.of(wrapper);
				
				var ctor = wrapper.getConstructor(type);
				
				return new WrapperRes<>(
					struct,
					Access.makeLambda(ctor, MethodHandles.privateLookupIn(wrapper, lookup), Function.class)
				);
			}catch(Throwable e){
				Log.warn("Failed to generate {}#red\nBytecode:\n{}", className, (Supplier<?>)() -> BytecodeUtils.classToString(file));
				throw e;
			}
		}catch(MalformedJorth e){
			throw new RuntimeException("Failed to write jorth for " + typeName, e);
		}catch(IllegalAccessException|NoSuchMethodException e){
			throw new RuntimeException("Failed to create class for " + typeName, e);
		}
	}
	
	private static String makeTypeName(Class<?> type){
		int dims = 0;
		var cl   = type;
		while(cl.isArray()){
			dims++;
			cl = cl.componentType();
		}
		
		return cl.getSimpleName() + "_arr".repeat(dims);
	}
}
