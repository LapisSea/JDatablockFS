package com.lapissea.dfs.tests;

import com.lapissea.dfs.io.impl.MemoryData;
import org.testng.annotations.Test;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

public class IOTransactionScopeTests{
	
	private static MemoryData source(AtomicInteger writes){
		return MemoryData.builder().withRaw(new byte[4]).withOnWrite((data, changed) -> writes.incrementAndGet()).build();
	}
	
	/// A root transaction holds the source for its whole life, another thread waits for it to commit, even to read.
	@Test
	public void otherThreadsWaitForTheOpenTransaction() throws Exception{
		var writes = new AtomicInteger();
		var source = source(writes);
		var opened = new CountDownLatch(1);
		try(var executor = Executors.newSingleThreadExecutor()){
			var first = source.openIOTransaction();
			try(var io = source.ioAt(0)){
				io.writeInt1(11);
			}
			
			var worker = executor.submit(() -> {
				try(var scope = source.openIOTransaction()){
					opened.countDown();
					assertEquals(source.readAll(), new byte[]{11, 0, 0, 0}, "Sees the committed first transaction");
					try(var io = source.ioAt(1)){
						io.writeInt1(12);
					}
					scope.commit();
				}
				return null;
			});
			try{
				assertFalse(opened.await(200, TimeUnit.MILLISECONDS), "Second transaction opened while the first is open");
				assertEquals(writes.get(), 0);
				first.commit();
			}finally{
				first.close();
			}
			assertEquals(writes.get(), 1);
			
			assertTrue(opened.await(10, TimeUnit.SECONDS), "Second transaction did not open after the first closed");
			worker.get(10, TimeUnit.SECONDS);
		}
		assertEquals(writes.get(), 2);
		assertEquals(source.readAll(), new byte[]{11, 12, 0, 0});
		try(var io = source.io()){
			assertTrue(io.isDirect());
		}
	}
	
	/**
	 * Nested scopes join their root, which applies everything once when it closes. Closing a scope again does nothing,
	 * also while a later transaction is open.
	 */
	@Test
	public void nestedScopesAndRepeatedCloseDoNotAffectLaterTransactions() throws IOException{
		var writes = new AtomicInteger();
		var source = source(writes);
		var parent = source.openIOTransaction();
		var child  = source.openIOTransaction();
		try(var io = source.ioAt(0)){
			io.writeInt1(10);
		}
		child.commit();
		child.close();
		assertEquals(writes.get(), 0, "A nested scope applies nothing on its own");
		try(var io = source.io()){
			assertFalse(io.isDirect());
		}
		parent.commit();
		parent.close();
		assertEquals(writes.get(), 1);
		
		try(var later = source.openIOTransaction()){
			try(var io = source.ioAt(1)){
				io.writeInt1(20);
			}
			parent.close();
			child.close();
			assertEquals(writes.get(), 1);
			assertEquals(source.readAll(), new byte[]{10, 20, 0, 0});
			try(var io = source.io()){ assertFalse(io.isDirect()); }
			later.commit();
		}
		assertEquals(writes.get(), 2);
		try(var io = source.io()){ assertTrue(io.isDirect()); }
	}
	
	/// Closing without a commit rolls back, and a failed nested scope takes its whole root with it.
	@Test
	public void uncommittedScopesRollBack() throws IOException{
		var writes = new AtomicInteger();
		var source = source(writes);
		
		try(var tx = source.openIOTransaction()){
			try(var io = source.ioAt(0)){
				io.writeInt1(1);
			}
		}
		assertEquals(writes.get(), 0);
		assertEquals(source.readAll(), new byte[4]);
		
		var parent = source.openIOTransaction();
		try(var io = source.ioAt(1)){
			io.writeInt1(2);
		}
		var child = source.openIOTransaction();
		try(var io = source.ioAt(2)){
			io.writeInt1(3);
		}
		child.close();
		assertThrows(IllegalStateException.class, parent::commit);
		parent.close();
		assertEquals(writes.get(), 0);
		assertEquals(source.readAll(), new byte[4], "The parent's own writes roll back too");
		
		try(var tx = source.openIOTransaction()){
			try(var io = source.ioAt(3)){
				io.writeInt1(4);
			}
			tx.commit();
		}
		assertEquals(writes.get(), 1, "A rolled back root leaves later transactions working");
		assertEquals(source.readAll(), new byte[]{0, 0, 0, 4});
	}
}
