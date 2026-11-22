package com.lapissea.jorth;

import com.lapissea.jorth.exceptions.MalformedJorth;
import com.lapissea.jorth.lang.ClassName;
import com.lapissea.util.LogUtil;
import com.lapissea.util.function.UnsafeBiConsumer;
import com.lapissea.util.function.UnsafeConsumer;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.testng.annotations.DataProvider;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntSupplier;
import java.util.function.IntUnaryOperator;
import java.util.function.Supplier;
import java.util.stream.Collectors;

public final class TestUtils{
	
	public static String autoName(){
		return "test.CL_" + StackWalker.getInstance().walk(
			s -> s.skip(1)
			      .findFirst()
			      .map(StackWalker.StackFrame::getMethodName)
			      .orElse("Unknown")
		);
	}
	
	static Class<?> generateAndLoadInstanceSimple(
		String className,
		UnsafeConsumer<ClassDefinition, MalformedJorth> generator
	) throws ReflectiveOperationException, MalformedJorth{
		return generateAndLoadInstance(className, cw -> {
			cw.name(ClassName.dotted(className));
			generator.accept(cw);
		});
	}
	
	static Class<?> generateAndLoadInstance(
		String className,
		UnsafeConsumer<ClassDefinition, MalformedJorth> generator
	) throws ReflectiveOperationException, MalformedJorth{
		
		ClassDefinition cw = new ClassDefinition(null);
		generator.accept(cw);
		byte[] byt = cw.getClassFile();
		
		var loader = new ClassLoader(TestUtils.class.getClassLoader()){
			@Override
			protected Class<?> findClass(String name) throws ClassNotFoundException{
				if(ClassName.dotted(name).equals(cw.name())){
					BytecodeUtils.printClass(byt);
					return defineClass(name, ByteBuffer.wrap(byt), null);
				}
				return super.findClass(name);
			}
		};
		
		var cls = Class.forName(className, true, loader);
		if(!cls.getName().equals(className)) throw new AssertionError(cls.getName() + " " + className);
		
		LogUtil.println("Compiled:", cls);
		LogUtil.println("========================================================================");
		LogUtil.println();
		return cls;
	}
	
	static Class<?> generateAndLoadInstanceMulti(
		List<String> classes,
		UnsafeBiConsumer<String, ClassDefinition, MalformedJorth> generator
	) throws ReflectiveOperationException{
		
		var classNames = classes.stream().map(ClassName::dotted).collect(Collectors.toSet());
		
		var loader = new ClassLoader(TestUtils.class.getClassLoader()){
			@Override
			protected Class<?> findClass(String name) throws ClassNotFoundException{
				if(classNames.contains(ClassName.slashed(name))){
					
					byte[] byt;
					try{
						ClassDefinition cw = new ClassDefinition(this);
						generator.accept(name, cw);
						byt = cw.getClassFile();
					}catch(Throwable e){
						e.printStackTrace();
						throw new RuntimeException(e);
					}
					
					BytecodeUtils.printClass(byt);
					
					return defineClass(name, ByteBuffer.wrap(byt), null);
				}
				return super.findClass(name);
			}
		};
		
		var className = classes.getFirst();
		
		var cls = Class.forName(className, true, loader);
		if(!cls.getName().equals(className)) throw new AssertionError(cls.getName() + " " + className);
		
		LogUtil.println("Compiled:", cls);
		LogUtil.println("========================================================================");
		LogUtil.println();
		return cls;
	}
	
	private static Type parm(Type raw, Type... parms){
		return new ParameterizedType(){
			@Override
			public Type[] getActualTypeArguments(){ return parms; }
			@Override
			public Type getRawType(){ return raw; }
			@Override
			public Type getOwnerType(){ return null; }
		};
	}
	
	public record TArg(String name, Class<?> type){ }
	
	public record InterfaceTemplate<T>(Type type, String functionName, List<TArg> args, Type returns){ }
	
	public static final InterfaceTemplate<IntUnaryOperator> INT_UNARY_OPERATOR = new InterfaceTemplate<>(
		IntUnaryOperator.class, "applyAsInt", List.of(new TArg("num", int.class)), int.class
	);
	public static final InterfaceTemplate<Supplier<String>> STRING_SUPPLIER    = new InterfaceTemplate<>(
		parm(Supplier.class, String.class), "get", List.of(), Object.class
	);
	public static final InterfaceTemplate<IntSupplier>      INT_SUPPLIER       = new InterfaceTemplate<>(
		IntSupplier.class, "getAsInt", List.of(), int.class
	);
	
	public static <T> T generateInterface(
		String name,
		InterfaceTemplate<T> template,
		UnsafeConsumer<CodeBlock, MalformedJorth> generator
	) throws ReflectiveOperationException, MalformedJorth{
		var cls = generateAndLoadInstance(name, cd -> {
			cd.name(ClassName.dotted(name)).implement(template.type);
			var fn = cd.function(template.functionName);
			for(var arg : template.args){
				fn.arg(arg.type(), arg.name());
			}
			if(template.returns != null){
				fn.returns(template.returns);
			}
			fn.annotation(Override.class);
			generator.accept(fn.body());
		});
		
		Object instO = cls.getConstructor().newInstance();
		Class<?> type = switch(template.type){
			case Class<?> c -> c;
			case ParameterizedType pt -> (Class<?>)pt.getRawType();
			default -> throw new IllegalStateException("Unexpected value: " + template.type);
		};
		//noinspection unchecked
		return (T)type.cast(instO);
	}
	
	/// Builds the class file without loading it, so emitted bytes can be inspected.
	static byte[] generateBytes(UnsafeConsumer<ClassDefinition, MalformedJorth> generator) throws MalformedJorth{
		var cd = new ClassDefinition(null);
		cd.name(ClassName.dotted(autoName()));
		generator.accept(cd);
		return cd.getClassFile();
	}
	
	/// Collects the opcodes of one method of a generated class file.
	static List<Integer> collectOpcodes(byte[] bytes, String methodName){
		var ops = new ArrayList<Integer>();
		new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9){
			@Override
			public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions){
				if(!name.equals(methodName)) return null;
				return new MethodVisitor(Opcodes.ASM9){
					@Override
					public void visitInsn(int opcode){
						ops.add(opcode);
					}
					@Override
					public void visitIntInsn(int opcode, int operand){
						ops.add(opcode);
					}
					@Override
					public void visitTypeInsn(int opcode, String type){
						ops.add(opcode);
					}
					@Override
					public void visitVarInsn(int opcode, int var){
						ops.add(opcode);
					}
					@Override
					public void visitFieldInsn(int opcode, String owner, String name, String descriptor){
						ops.add(opcode);
					}
					@Override
					public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface){
						ops.add(opcode);
					}
				};
			}
		}, ClassReader.SKIP_FRAMES);
		return ops;
	}
	
	@DataProvider
	public static Object[][] equalityRows(){
		return new Object[][]{
			{Object.class, new Object(), new Object(), false},
			{Object.class, "same", "same", true},
			{int.class, 1, 2, false},
			{int.class, 42, 42, true},
			{long.class, 1L, 2L, false},
			{long.class, 999L, 999L, true},
			{float.class, 1.0f, 2.0f, false},
			{float.class, 3.14f, 3.14f, true},
			{double.class, 1.0, 2.0, false},
			{double.class, 2.718, 2.718, true},
			{boolean.class, true, false, false},
			{boolean.class, true, true, true},
			{char.class, 'a', 'b', false},
			{char.class, 'x', 'x', true},
			{byte.class, (byte)1, (byte)2, false},
			{byte.class, (byte)7, (byte)7, true},
			{short.class, (short)1, (short)2, false},
			{short.class, (short)10, (short)10, true},
			};
	}
}
