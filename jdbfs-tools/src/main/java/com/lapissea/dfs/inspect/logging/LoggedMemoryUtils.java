package com.lapissea.dfs.inspect.logging;

import com.lapissea.dfs.inspect.AsyncLogConnection;
import com.lapissea.dfs.inspect.DBLogConnection;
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
			case SERVER ->
				connectOutput(new DBLogConnection.OfRemote(new InetSocketAddress(InetAddress.getLoopbackAddress(), config.negotiationPort())), config);
			// TODO: Open the local display once the new debugger display lands.
			case LOCAL -> throw new UnsupportedOperationException("The local display is not available yet");
		};
	}
	private static DBLogConnection connectOutput(DBLogConnection connection, MemoryLogConfig config){
		return config.threadedOutput()? new AsyncLogConnection(connection) : connection;
	}
	public static MemoryData loggedMemory(String name, DBLogConnection connection){
		return MemoryData.builder().withOnWrite(connection.openSession(name).getIOHook()).build();
	}
}
