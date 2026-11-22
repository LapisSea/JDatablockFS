package com.lapissea.dfs.inspect;

import com.lapissea.dfs.inspect.logging.LoggedMemoryUtils;
import com.lapissea.dfs.inspect.logging.MemoryLogConfig;
import com.lapissea.dfs.io.impl.MemoryData;
import org.testng.SkipException;
import org.testng.annotations.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.LongStream;

/**
 * Opt-in real window check: synchronous output must be released by rendered frames.
 */
public class LocalLoggingGpuTest{
	@Test(timeOut = 60000)
	public void localFactoryPresentsFramesAndReopensOnTheSameOwnerThread() throws Exception{
		if(!Boolean.getBoolean("display.gpu")) throw new SkipException("Requires Vulkan and a desktop session");
		var stateFile = Path.of("winRemember.json");
		var state     = Files.exists(stateFile)? Files.readAllBytes(stateFile) : null;
		try{
			for(boolean threaded : new boolean[]{false, true}){
				try(var connection = LoggedMemoryUtils.createConnection(new MemoryLogConfig(Map.of("loggerType", "LOCAL", "threadedOutput", threaded)));
				    var session = connection.openSession("local-window")){
					session.getIOHook().writeEvent(MemoryData.viewOf(new byte[]{1}), LongStream.of(0));
					session.getIOHook().writeEvent(MemoryData.viewOf(new byte[]{2}), LongStream.of(0));
				}
			}
		}finally{
			if(state == null) Files.deleteIfExists(stateFile);
			else Files.write(stateFile, state);
		}
	}
}
