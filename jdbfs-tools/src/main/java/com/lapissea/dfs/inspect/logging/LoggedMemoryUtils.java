package com.lapissea.dfs.inspect.logging;

import com.lapissea.dfs.inspect.AsyncLogConnection;
import com.lapissea.dfs.inspect.DBLogConnection;
import com.lapissea.dfs.inspect.LocalLogConnection;
import com.lapissea.dfs.inspect.display.vk.VulkanCore;
import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.dfs.logging.Log;
import com.lapissea.util.LateInit;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;

public final class LoggedMemoryUtils{
	public static LateInit.Safe<DBLogConnection> createConnectionFromConfig(){
		return new LateInit.Safe<>(() -> createConnection(MemoryLogConfig.read()), Thread::startVirtualThread);
	}
	public static DBLogConnection createConnection(MemoryLogConfig config){
		try{ return connect(config.loggerType(), config); }catch(IOException|RuntimeException e){
			Log.warn("Unable to start {} logger; using {}: {}", config.loggerType(), config.loggerFallbackType(), e);
			try{ return connect(config.loggerFallbackType(), config); }catch(IOException e2){ throw new UncheckedIOException(e2); }
		}
	}
	private static DBLogConnection connect(MemoryLogConfig.LoggerType type, MemoryLogConfig config) throws IOException{
		return switch(type){
			case NONE -> DBLogConnection.Blank.INSTANCE;
			case SERVER -> connectOutput(new DBLogConnection.OfRemote(
				new InetSocketAddress(InetAddress.getLoopbackAddress(), config.negotiationPort())
			), config);
			case LOCAL -> {
				VulkanCore.prepareFormatting();
				var local = new LocalLogConnection(!config.threadedOutput());
				try{
					yield connectWithDisplay(connectOutput(local, config), LocalDisplayHost.attach(local));
				}catch(RuntimeException e){
					local.close();
					throw e;
				}
			}
		};
	}
	private static DBLogConnection connectOutput(DBLogConnection connection, MemoryLogConfig config){
		return config.threadedOutput()? new AsyncLogConnection(connection) : connection;
	}
	private static DBLogConnection connectWithDisplay(DBLogConnection connection, Runnable closeDisplay){
		return new DBLogConnection(){
			@Override
			public boolean isOpen(){ return connection.isOpen(); }
			@Override
			public DBLogConnection.Session openSession(String name){ return connection.openSession(name); }
			@Override
			public void close() throws IOException{
				try{ if(connection instanceof AsyncLogConnection async) async.flush(); }finally{ closeDisplay.run(); connection.close(); }
			}
		};
	}
	public static MemoryData loggedMemory(String name, DBLogConnection connection){
		return MemoryData.builder().withOnWrite(connection.openSession(name).getIOHook()).build();
	}
}
