package com.lapissea.dfs.inspect;

import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.dfs.logging.Log;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

public final class FileWatch implements Closeable{
	
	private final    Path                    file;
	private final    WatchService            watcher;
	private final    LocalLogConnection      capture;
	private final    DBLogConnection.Session session;
	private final    Thread                  thread;
	private volatile boolean                 closed;
	private          byte[]                  previous;
	
	public SessionSetView view(){ return capture.view; }
	
	public FileWatch(Path file) throws IOException{
		this.file = file.toAbsolutePath().normalize();
		watcher = this.file.getFileSystem().newWatchService();
		
		this.file.getParent().register(
			watcher,
			StandardWatchEventKinds.ENTRY_CREATE,
			StandardWatchEventKinds.ENTRY_MODIFY,
			StandardWatchEventKinds.ENTRY_DELETE
		);
		
		capture = new LocalLogConnection(false);
		session = capture.openSession("File: " + this.file);
		
		thread = Thread.ofVirtual().name("Database file watcher").start(this::run);
	}
	
	private void run(){
		boolean pending = true;
		while(!closed){
			try{
				var key = watcher.poll(100, TimeUnit.MILLISECONDS);
				if(key != null){
					for(var event : key.pollEvents())
						if(event.kind() == StandardWatchEventKinds.OVERFLOW || file.getFileName().equals(event.context())) pending = true;
					if(!key.reset()) break;
				}
				if(pending) pending = !snapshot();
			}catch(InterruptedException|ClosedWatchServiceException e){ return; }catch(IOException e){
				Log.warn("Unable to snapshot {}: {}", file, e);
				pending = true;
			}
		}
	}
	private boolean snapshot() throws IOException{
		byte[] bytes;
		try{
			var before = Files.readAttributes(file, BasicFileAttributes.class);
			bytes = Files.readAllBytes(file);
			var after = Files.readAttributes(file, BasicFileAttributes.class);
			
			if(before.size() != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime()) || !Objects.equals(before.fileKey(), after.fileKey())){
				return false;
			}
		}catch(NoSuchFileException e){
			bytes = new byte[0];
		}
		if(Arrays.equals(previous, bytes)){
			return true;
		}
		
		if(bytes.length == 0 && previous != null){
			session.clear();
		}
		
		byte[] last = previous, next = bytes;
		
		var stream = LongStream.range(0, bytes.length).filter(i -> last == null || i>=last.length || last[(int)i] != next[(int)i]);
		session.getIOHook()
		       .writeEvent(MemoryData.viewOf(bytes), stream);
		
		previous = bytes;
		return true;
	}
	
	@Override
	public void close() throws IOException{
		closed = true;
		watcher.close();
		thread.interrupt();
		try{
			thread.join();
		}catch(InterruptedException e){
			Thread.currentThread().interrupt();
		}
		capture.close();
	}
}
