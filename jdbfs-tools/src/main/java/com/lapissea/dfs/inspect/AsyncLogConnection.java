package com.lapissea.dfs.inspect;

import com.lapissea.dfs.io.IOHook;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Makes debug connection async, meaning execution will be faster but line by line debugging will not be reliable and up to date
 */
public final class AsyncLogConnection implements DBLogConnection{
	private final    DBLogConnection    delegate;
	private final    ThreadPoolExecutor output = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
	                                                                    new ArrayBlockingQueue<>(4), Thread.ofVirtual().name("Database log output").factory(), (task, executor) -> {
		try{
			while(!executor.isShutdown()) if(executor.getQueue().offer(task, 100, TimeUnit.MILLISECONDS)) return;
			throw new RejectedExecutionException("Logging output closed");
		}catch(InterruptedException e){
			Thread.currentThread().interrupt();
			throw new RejectedExecutionException(e);
		}
	});
	private volatile IOException        failure;
	public AsyncLogConnection(DBLogConnection delegate){ this.delegate = delegate; }
	private void checkFailure() throws IOException     { if(failure != null) throw new IOException("Asynchronous logging failed", failure); }
	private <T> T ordered(Callable<T> action) throws IOException{
		try{
			return output.submit(() -> {
				checkFailure();
				return action.call();
			}).get();
		}catch(InterruptedException e){
			Thread.currentThread().interrupt();
			throw new IOException(e);
		}catch(ExecutionException e){
			if(e.getCause() instanceof IOException io) throw io;
			throw new IOException(e.getCause());
		}
	}
	@Override
	public boolean isOpen(){ return !output.isShutdown() && delegate.isOpen(); }
	@Override
	public Session openSession(String name){
		final Session session;
		try{ session = ordered(() -> delegate.openSession(name)); }catch(IOException e){ throw new UncheckedIOException(e); }
		return new Session(){
			private boolean closed;
			@Override
			public IOHook getIOHook(){ return (data, writes) -> { synchronized(this){ if(!closed) logSnapshot(Snapshot.capture(data, writes)); } }; }
			@Override
			public synchronized void logSnapshot(Snapshot snapshot) throws IOException{
				if(closed) return;
				if(output.isShutdown()) return;
				checkFailure();
				output.execute(() -> {
					try{ session.logSnapshot(snapshot); }catch(IOException e){ failure = e; }catch(RuntimeException e){
						failure = new IOException(e);
					}
				});
			}
			@Override
			public synchronized byte[] readFrame(long uid) throws IOException{ return ordered(() -> session.readFrame(uid)); }
			@Override
			public synchronized SessionStats readStats() throws IOException{ return ordered(session::readStats); }
			@Override
			public synchronized void clear() throws IOException{
				ordered(() -> {
					session.clear();
					return null;
				});
			}
			@Override
			public synchronized void delete() throws IOException{
				closed = true;
				ordered(() -> {
					session.delete();
					return null;
				});
			}
			@Override
			public synchronized void close() throws IOException{
				if(closed) return;
				closed = true;
				ordered(() -> {
					session.close();
					return null;
				});
			}
		};
	}
	public void flush() throws IOException{ ordered(() -> null); }
	@Override
	public void close() throws IOException{
		output.shutdown();
		try{
			while(!output.awaitTermination(1, TimeUnit.SECONDS)){ }
		}catch(InterruptedException e){
			Thread.currentThread().interrupt();
			throw new IOException(e);
		}finally{ delegate.close(); }
		checkFailure();
	}
}
