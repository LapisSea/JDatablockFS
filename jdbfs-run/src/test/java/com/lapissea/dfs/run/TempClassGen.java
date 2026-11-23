package com.lapissea.dfs.run;

import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.compilation.JorthUtils;
import com.lapissea.iterableplus.Iters;
import com.lapissea.jorth.ClassDefinition;
import com.lapissea.jorth.CodeBlock;
import com.lapissea.jorth.FunctionDefinition;
import com.lapissea.jorth.exceptions.MalformedJorth;
import com.lapissea.jorth.lang.ClassName;
import com.lapissea.jorth.lang.type.GenericType;
import com.lapissea.jorth.lang.type.Visibility;
import com.lapissea.util.function.UnsafeConsumer;

import java.lang.annotation.Annotation;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.random.RandomGenerator;
import java.util.stream.Stream;

public final class TempClassGen{
	
	public interface CodePart{
		void write2(CodeBlock body);
	}
	
	public sealed interface CtorType{
		record Empty(Map<String, Object> values) implements CtorType{
			public Empty(){
				this(Map.of());
			}
		}
		
		record Some(List<String> fieldNames) implements CtorType{ }
		
		record All() implements CtorType{ }
	}
	
	public record FieldGen(
		String name, Visibility visibility, boolean isFinal, Type type,
		Iterable<Annotation> annotations, Function<RandomGenerator, Object> generator
	){
		@Override
		public String toString(){
			return Iters.from(annotations).joinAsOptionalStr("\n", "", "\n", a -> "@" + a.annotationType().getSimpleName()).orElse("") +
			       visibility.toString().toLowerCase() + " " + (isFinal? "final " : "") + type.getTypeName() + " " + name + ";";
		}
		@Override
		public boolean equals(Object o){
			return this == o ||
			       o instanceof FieldGen that &&
			       this.isFinal == that.isFinal &&
			       this.visibility == that.visibility &&
			       this.type.equals(that.type) &&
			       this.name.equals(that.name) &&
			       this.annotations.equals(that.annotations) &&
			       (this.generator == null) == (that.generator == null);
		}
		@Override
		public int hashCode(){
			int result = name.hashCode();
			result = 31*result + type.hashCode();
			result = 31*result + annotations.hashCode();
			result = 31*result + Boolean.hashCode(isFinal);
			return result;
		}
	}
	
	public record ClassGen(
		String name,
		List<FieldGen> fields,
		Set<CtorType> constructors,
		Class<?> parent,
		List<Annotation> annotations,
		List<UnsafeConsumer<ClassDefinition, MalformedJorth>> extras
	){
		public ClassGen{
			Objects.requireNonNull(name);
			Objects.requireNonNull(fields);
			Objects.requireNonNull(constructors);
			Objects.requireNonNull(annotations);
			Objects.requireNonNull(extras);
			
			constructors = Iters.from(constructors).filter(c -> {
				return fieldsCtorFits(switch(c){
					case CtorType.All ignored -> fields;
					case CtorType.Empty ignored -> List.of();
					case CtorType.Some(var names) -> Iters.from(fields).filter(f -> names.contains(f.name)).toList();
				});
			}).toModSet();
		}
		
		@Override
		public String toString(){
			return "class " + name + " " + (parent != null? "extends " + parent.getSimpleName() + " " : "") + "{" +
			       Iters.concat(
				            Iters.from(fields),
				            List.of(""),
				            Iters.from(constructors)
			            )
			            .flatMapArray(e -> e.toString().split("\n"))
			            .map(String::trim)
			            .joinAsStr("\n", l -> "\t" + l) +
			       "\n}";
		}
		public ClassGen withName(String name){
			return new ClassGen(name, fields, constructors, parent, annotations, List.of());
		}
		public ClassGen withAnnotation(Annotation annotation){
			return new ClassGen(name, fields, constructors, parent, Stream.concat(annotations.stream(), Stream.of(annotation)).toList(), List.of());
		}
	}
	
	public static Class<IOInstance<?>> gen(ClassGen classGen){
		try{
			var cl = new ClassLoader(TempClassGen.class.getClassLoader()){
				static{ ClassLoader.registerAsParallelCapable(); }
				
				@Override
				protected Class<?> findClass(String name) throws ClassNotFoundException{
					if(name.equals(classGen.name)){
						var bytecode = makeClass(this, classGen);
						return defineClass(name, bytecode, 0, bytecode.length);
					}
					throw new ClassNotFoundException(name);
				}
			};
			//noinspection unchecked
			return (Class<IOInstance<?>>)cl.loadClass(classGen.name);
		}catch(ClassNotFoundException e){
			throw new RuntimeException(e);
		}
	}
	
	public static Class<IOInstance<?>> genIn(MethodHandles.Lookup lookup, ClassGen classGen){
		try{
			//noinspection unchecked
			return (Class<IOInstance<?>>)lookup.defineClass(makeClass(lookup.lookupClass().getClassLoader(), classGen));
		}catch(IllegalAccessException e){
			throw new RuntimeException(e);
		}
	}
	
	private static byte[] makeClass(ClassLoader cl, ClassGen classGen){
		try{
			var cw = new ClassDefinition(cl).finalAcc();
			JorthUtils.writeAnnotations(cw, classGen.annotations);
			if(classGen.parent != null){
				cw.extendsType(classGen.parent);
			}
			cw.name(ClassName.dotted(classGen.name));
			
			if(classGen.parent != null){
				cw.staticInit()
				  .body()
				  .call(IOInstance.class, "allowFullAccess", e -> e.call(MethodHandles.class, "lookup"));
			}
			
			for(FieldGen field : classGen.fields){
				var f = cw.field(field.type, field.name).visibility(field.visibility);
				if(field.isFinal) f.finalAcc();
				JorthUtils.writeAnnotations(f, field.annotations);
			}
			
			for(var ctor : classGen.constructors){
				switch(ctor){
					case CtorType.All ignored -> writeFieldsCtor(cw, classGen.fields);
					case CtorType.Empty empty -> {
						var body = cw.instanceInit()
						             .body()
						             .callSuper(e -> { });
						
						for(var e : empty.values.entrySet()){
							var name = e.getKey();
							if(Iters.from(classGen.fields).map(FieldGen::name).noneEquals(name)){
								throw new IllegalArgumentException(name + " is not a field");
							}
							var val = e.getValue();
							if(val instanceof CodePart block){
								block.write2(body);
							}else{
								body.val(val);
							}
							body.setThis(name);
						}
					}
					case CtorType.Some(var names) -> {
						List<FieldGen> list = new ArrayList<>(names.size());
						for(String name : names){
							list.add(classGen.fields.stream().filter(e -> e.name.equals(name)).findFirst().orElseThrow());
						}
						writeFieldsCtor(cw, list);
					}
				}
				for(var extra : classGen.extras){
					extra.accept(cw);
				}
			}
			
			return cw.getClassFile();
		}catch(MalformedJorth e){
			throw new RuntimeException("Failed to generate class", e);
		}
	}
	
	public static boolean fieldsCtorFits(List<FieldGen> fields){
		var types = Iters.from(fields).toList(f -> GenericType.of(f.type));
		return FunctionDefinition.argSlots(false, types)<=FunctionDefinition.MAX_ARG_SLOTS;
	}
	
	private static void writeFieldsCtor(ClassDefinition cw, List<FieldGen> fields) throws MalformedJorth{
		var init = cw.instanceInit();
		
		for(FieldGen field : fields){
			init.arg(field.type, field.name);
		}
		var body = init.body()
		               .callSuper(e -> { });
		
		for(FieldGen field : fields){
			body.get(field.name)
			    .setThis(field.name);
		}
	}
	
	
}
