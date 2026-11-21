package com.lapissea.dfs.inspect;

import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.inspect.frame.FrameUtils;
import com.lapissea.dfs.io.IOInterface;
import com.lapissea.dfs.io.impl.MemoryData;
import com.lapissea.dfs.objects.Blob;
import com.lapissea.dfs.objects.collections.IOList;
import com.lapissea.dfs.objects.collections.IOMap;
import com.lapissea.iterableplus.Iters;
import com.lapissea.util.LogUtil;
import com.lapissea.util.WeakValueHashMap;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

public final class FrameDB implements Closeable{
	
	static{
		Thread.ofVirtual().start(() -> {
			try{
				var db = new FrameDB(MemoryData.empty());
				db.store("\0", new IPC.FullFrame(0, new byte[0], new IPC.RangeSet(new long[0]), "foo.bar(String):123"));
				db.store("\0", new IPC.DiffFrame(1, 0, -1, new FrameUtils.DiffBlock[0], new IPC.RangeSet(new long[0]), ""));
				db.clear("\0");
			}catch(IOException e){
				e.printStackTrace();
			}
			LogUtil.println("Preloaded FrameDB IO ops");
		});
	}
	
	public record DiffPolicy(int maxDepth, long maxPatchBytes, int maxParts, boolean verifySquashes){
		public DiffPolicy{
			if(maxDepth<1 || maxPatchBytes<1 || maxParts<1) throw new IllegalArgumentException("Diff budgets must be positive");
		}
		public static DiffPolicy defaults(){ return new DiffPolicy(Integer.getInteger("dfs.inspect.diff.maxDepth", 50), Long.getLong("dfs.inspect.diff.maxPatchBytes", 8L*1024*1024), Integer.getInteger("dfs.inspect.diff.maxParts", 4096), Boolean.getBoolean("dfs.inspect.diff.verifySquashes")); }
		long byteBudget(long size)         { return Math.clamp(size*2, Math.min(65536L, maxPatchBytes), maxPatchBytes); }
	}
	
	private final DiffPolicy    policy;
	private final Cluster       cluster;
	private final ReentrantLock lock = new ReentrantLock(true);//Fair: continuous ingest must not starve display queries
	
	private record LockHolder(Thread thread, String base, String what, Throwable site, long sinceNanos, long releasedNanos){
		private static final long LIVE = -1;
		boolean isLive(){ return releasedNanos == LIVE; }
		String describe(long nowNanos){
			var heldMs = ((isLive()? nowNanos : releasedNanos) - sinceNanos)/1_000_000L;
			return (isLive()? "held by '" : "last holder '") + thread.getName() + "' in '" + what + "' for " + heldMs + "ms" + (isLive()? "" : ", released " + ((nowNanos - releasedNanos)/1_000_000L) + "ms ago");
		}
	}
	
	private volatile     LockHolder lockCurrent;
	private volatile     LockHolder lockLast;
	private static final long       LOCK_WARN_NANOS = Long.getLong("dfs.inspect.lock.warnMs", 1_000)*1_000_000L;
	
	private void lock(String what){
		if(lock.getHoldCount()>0){
			lock.lock();
			return;
		}
		long    start     = System.nanoTime();
		long    nextWarn  = start + LOCK_WARN_NANOS;
		boolean firstWarn = true;
		try{
			while(!lock.tryLock(250, TimeUnit.MILLISECONDS)){
				long now = System.nanoTime();
				if(now>=nextWarn){
					var held    = lockCurrent != null? lockCurrent : lockLast;
					var message = "Waited " + ((now - start)/1_000_000L) + "ms for FrameDB lock in '" + what + "' (queued: " + lock.getQueueLength() + "), " + (held == null? "no recorded holder" : held.describe(now));
					if(firstWarn){
						new Throwable(message).printStackTrace();
						if(held != null) held.site().printStackTrace();
						firstWarn = false;
						if(lock.hasQueuedThreads()){
							lock.lock();
							break;
						}
					}else System.err.println(message);
					nextWarn = now + LOCK_WARN_NANOS;
				}
			}
		}catch(InterruptedException e){
			Thread.currentThread().interrupt();
			lock.lock();//Fall back to uninterruptible acquire
		}
		lockCurrent = lockLast = new LockHolder(Thread.currentThread(), what, what, new Throwable("FrameDB lock acquired here by '" + Thread.currentThread().getName() + "' after " + ((System.nanoTime() - start)/1_000_000L) + "ms"), System.nanoTime(), LockHolder.LIVE);
	}
	
	private void lockPhase(String phase){
		var h = lockCurrent;
		if(h != null)
			lockCurrent = lockLast = new LockHolder(
				h.thread(), h.base(),
				h.base() + " [" + phase + "]",
				h.site(), h.sinceNanos(), LockHolder.LIVE
			);
	}
	private boolean tryLock(String what){
		if(lock.getHoldCount()>0){
			return lock.tryLock();
		}
		if(!lock.tryLock()) return false;
		
		lockCurrent = lockLast = new LockHolder(
			Thread.currentThread(), what, what,
			new Throwable("FrameDB lock acquired here by '" + Thread.currentThread().getName() + "'"),
			System.nanoTime(), LockHolder.LIVE
		);
		
		return true;
	}
	
	private void unlock(){
		if(lock.getHoldCount() == 1){
			var held = lockCurrent;
			if(held != null) lockLast = new LockHolder(held.thread(), held.base(), held.what(), held.site(), held.sinceNanos(), System.nanoTime());
			lockCurrent = null;
		}
		lock.unlock();
	}
	private final LongSupplier clock;
	private final AtomicLong   ingestion     = new AtomicLong();
	private final AtomicLong   layoutVersion = new AtomicLong();
	
	private final    LinkedHashMap<String, Integer> optimizationCursors = new LinkedHashMap<>();
	private final    HashMap<String, Integer>       optimizedUpTo       = new HashMap<>();
	private volatile long                           lastIngest;
	private volatile boolean                        closed;
	private          Thread                         optimizer;
	private volatile OptimizationStatus             optimizationStatus  = new OptimizationStatus("Waiting for ingestion", 0, 0, 0, "");
	
	public record IdlePolicy(
		long idleMillis, int candidates, long workingBytes, long sliceMillis,
		int maxStoredPercent, int minGainPercent, int readPerStoredByte
	){
		public IdlePolicy{
			if(idleMillis<0 || candidates<1 || workingBytes<6 || sliceMillis<1 || maxStoredPercent<100 || minGainPercent<1 || minGainPercent>99 || readPerStoredByte<1)
				throw new IllegalArgumentException("Invalid idle optimization policy");
		}
		public IdlePolicy(long idleMillis, int candidates, long workingBytes, long sliceMillis, int maxStoredPercent, int minGainPercent){
			this(idleMillis, candidates, workingBytes, sliceMillis, maxStoredPercent, minGainPercent, 128);
		}
		
		public static IdlePolicy defaults(){
			return new IdlePolicy(
				10000, 18, Long.getLong("dfs.inspect.diff.optimizer.workingBytes", 64L*1024*1024), 50,
				200, 10, 128
			);
		}
	}
	
	public record OptimizationStatus(String state, long inspected, long rewritten, long estimatedSavings, String error){ }
	public OptimizationStatus optimizationStatus(){ return optimizationStatus; }
	public long dependenciesVersion()             { return layoutVersion.get(); }
	
	/// should be called when a message arrives
	public void noteIngest(){
		lastIngest = clock.getAsLong();
		ingestion.incrementAndGet();
	}
	
	public void startIdleOptimizer(){ startIdleOptimizer(IdlePolicy.defaults()); }
	void startIdleOptimizer(IdlePolicy idle){
		lock("startIdleOptimizer");
		try{
			if(closed || optimizer != null) return;
			optimizer = Thread.ofVirtual().name("Stored frame optimizer").start(() -> {
				while(!closed){
					try{
						optimizeIdleSlice(idle);
						Thread.sleep(100);
					}catch(InterruptedException e){
						return;
					}catch(Exception e){
						var status = optimizationStatus;
						optimizationStatus = new OptimizationStatus("Optimization failed", status.inspected(), status.rewritten(), status.estimatedSavings(), e.toString());
						try{
							Thread.sleep(1000);
						}catch(InterruptedException interrupted){
							return;
						}
					}
				}
			});
		}finally{
			unlock();
		}
	}
	
	public FrameDB(IOInterface storage) throws IOException                   { this(storage, DiffPolicy.defaults()); }
	public FrameDB(IOInterface storage, DiffPolicy policy) throws IOException{ this(storage, policy, System::nanoTime); }
	FrameDB(IOInterface storage, DiffPolicy policy, LongSupplier clock) throws IOException{
		this.clock = clock;
		this.policy = Objects.requireNonNull(policy);
		cluster = Cluster.initOrOpen(storage);
	}
	
	@Override
	public void close() throws IOException{
		closed = true;
		Thread worker = optimizer;
		if(worker != null && worker != Thread.currentThread()){
			worker.interrupt();
			try{
				worker.join();
			}catch(InterruptedException e){
				Thread.currentThread().interrupt();
				throw new IOException("Interrupted closing optimizer", e);
			}
		}
		lock("close");
		try{
			if(cluster.getSource() instanceof Closeable closeable){
				closeable.close();
			}
		}finally{
			unlock();
		}
	}
	
	/**
	 * @return how many frames the session holds now
	 */
	public long store(String name, IPC.SendFrame frame) throws IOException{
		return storeAll(name, List.of(frame));
	}
	/**
	 * Stores frames, all or none.
	 *
	 * @return how many frames are in session
	 */
	public long storeAll(String name, List<? extends IPC.SendFrame> frames) throws IOException{
		if(frames.isEmpty()){
			throw new IllegalArgumentException("No frames to store");
		}
		
		noteIngest();
		var first = frames.getFirst();
		lock("store " + name + " " + first.getClass().getSimpleName() + " #" + first.uid() + (frames.size()>1? " +" + (frames.size() - 1) : ""));
		try{
			if(closed){
				throw new IOException("Frame database closed");
			}
			
			long count = 0;
			try(var transaction = cluster.getSource().openIOTransaction()){
				for(var frame : frames){
					count = storeFrame(name, frame);
				}
				transaction.commit();
			}catch(Throwable e){
				newestChains.remove(name);
				dependencyTrees.remove(name);
				rebuilt.removeSession(name);
				
				synchronized(cache){
					cache.clear();
				}
				throw e;
			}
			optimizationCursors.putIfAbsent(name, optimizedUpTo.getOrDefault(name, 1));
			layoutVersion.incrementAndGet();
			return count;
		}finally{
			unlock();
		}
	}
	
	private long storeFrame(String name, IPC.SendFrame frame) throws IOException{
		ChainInfo parent   = null;
		byte[]    contents = null;
		var ioFrame = switch(frame){
			case IPC.DiffFrame f -> {
				var frames = getFrames(name);
				lockPhase("chain-info");
				
				var     last    = newestChains.get(name);
				boolean follows = last != null && last.uid() == f.prevUid();
				
				var    chain     = follows? last.chain() : chainInfo(frames, f.prevUid());
				byte[] prevBytes = follows? last.contents() : null;
				
				parent = chain;
				long size       = f.newSize()<0? chain.size() : f.newSize();
				long patchBytes = 0;
				
				for(var part : f.parts()){
					patchBytes += part.data().length;
				}
				
				boolean large      = !FrameUtils.preferDiff(f.parts(), Math.toIntExact(size));
				boolean overBudget = chain.depth() + 1>policy.maxDepth() || chain.patchBytes() + patchBytes>policy.byteBudget(size) || chain.parts() + f.parts().length>policy.maxParts();
				
				if(large || overBudget){
					lockPhase("rebuild-prev");
					
					var previous = prevBytes != null? prevBytes : frames.get(f.prevUid()).resolve(frames::get);
					var current  = FrameUtils.applyDiff(previous, f.parts(), f.newSize());
					
					contents = current;
					
					if(large){
						lockPhase("write-full " + current.length);
						yield fullFrame(f, current);
					}
					
					var base = chain.base().resolve(frames::get);
					
					lockPhase("rebase-diff");
					var  rebased      = FrameUtils.computeDiff(base, current);
					long rebasedBytes = 0;
					
					for(var part : rebased.blocks()){
						rebasedBytes += part.data().length;
					}
					
					boolean mostlyWhole = FrameUtils.diffCost(rebased.blocks())*2>current.length;
					if(mostlyWhole || rebasedBytes>policy.byteBudget(current.length) || rebased.blocks().length>policy.maxParts()){
						lockPhase("write-full " + current.length);
						yield fullFrame(f, current);
					}
					
					if(policy.verifySquashes() && !Arrays.equals(current, FrameUtils.applyDiff(base, rebased.blocks(), rebased.newSize().orElse(-1)))){
						throw new IOException("Rebased diff verification failed: " + f.uid());
					}
					
					lockPhase("write-parts");
					var blob = storeParts(rebased.blocks());
					yield new IOFrame.Diff(
						blob.parts(), blob.blob(), f.uid(), chain.base().uid(),
						rebased.newSize().orElse(-1),
						rangeSetToIO(f.writes()), f.stacktrace(), f.writeIntervalNanos()
					);
				}
				
				if(prevBytes != null){
					contents = FrameUtils.applyDiff(prevBytes, f.parts(), f.newSize());
				}
				
				lockPhase("write-parts");
				var partsBlob = storeParts(f.parts());
				yield new IOFrame.Diff(
					partsBlob.parts(), partsBlob.blob(), f.uid(), f.prevUid(),
					f.newSize(),
					rangeSetToIO(f.writes()), f.stacktrace(), f.writeIntervalNanos()
				);
			}
			case IPC.FullFrame f -> {
				lockPhase("write-full " + f.data().length);
				var blob = newSyncBlob(f.data().length);
				blob.set(f.data());
				contents = f.data();
				yield new IOFrame.Full(f.uid(), blob, rangeSetToIO(f.writes()), f.stacktrace(), f.writeIntervalNanos());
			}
		};
		
		lockPhase("commit");
		long count = store(name, ioFrame);
		var  prev  = parent;
		var chain = switch(ioFrame){
			case IOFrame.Full full -> ChainInfo.of(full);
			case IOFrame.Diff diff when prev != null && diff.previousID == ((IPC.DiffFrame)frame).prevUid() -> prev.extend(diff);
			case IOFrame.Diff diff when prev != null && diff.previousID == prev.base().uid() -> ChainInfo.of(prev.base()).extend(diff);
			case IOFrame.Diff diff -> chainInfo(getFrames(name), diff.uid);
		};
		
		if(policy.verifySquashes()){
			var walked = chainInfo(getFrames(name), ioFrame.uid());
			if(walked.base().uid() != chain.base().uid() ||
			   !walked.equals(new ChainInfo(
				   walked.base(), chain.depth(), chain.patchBytes(),
				   chain.parts(), chain.size(), chain.peakSize(), chain.resizeBytes()
			   ))){
				throw new IOException("Remembered chain " + chain + " differs from the stored one " + walked);
			}
		}
		
		if(policy.verifySquashes() && contents != null && !Arrays.equals(contents, ioFrame.resolve(getFrames(name)::get))){
			throw new IOException("Remembered contents of " + ioFrame.uid() + " differ from the stored frame");
		}
		
		newestChains.put(name, new NewestChain(ioFrame.uid(), chain, contents));
		return count;
	}
	
	private record PartsBlob(Blob blob, ArrayList<IOFrame.Diff.Part> parts){ }
	private PartsBlob storeParts(FrameUtils.DiffBlock[] diffParts) throws IOException{
		var capacity = Iters.from(diffParts).mapToLong(p -> p.data().length).sum();
		var blob     = newSyncBlob(capacity);
		
		var parts = new ArrayList<IOFrame.Diff.Part>(diffParts.length);
		
		try(var io = blob.io()){
			for(var part : diffParts){
				var offset = io.getPos();
				io.write(part.data());
				
				var start = part.offset();
				var size  = part.data().length;
				parts.add(new IOFrame.Diff.Part(offset, new IOFrame.Range(start, size)));
			}
			assert io.getPos() == capacity;
		}
		return new PartsBlob(blob, parts);
	}
	
	private IOFrame.Full fullFrame(IPC.DiffFrame f, byte[] bytes) throws IOException{
		var blob = newSyncBlob(bytes.length);
		blob.set(bytes);
		return new IOFrame.Full(f.uid(), blob, rangeSetToIO(f.writes()), f.stacktrace(), f.writeIntervalNanos());
	}
	private record ChainInfo(IOFrame.Full base, int depth, long patchBytes, long parts, long size, long peakSize, long resizeBytes){
		static ChainInfo of(IOFrame.Full full) throws IOException{
			return new ChainInfo(full, 0, 0, 0, full.payloadSize(), full.payloadSize(), 0);
		}
		
		/// The same as walking the chain of a diff stored on top of this one.
		ChainInfo extend(IOFrame.Diff diff) throws IOException{
			long bytes;
			try(var io = diff.partsBuff.io()){ bytes = io.getSize(); }
			return new ChainInfo(
				base, depth + 1,
				patchBytes + bytes,
				parts + diff.parts.size(),
				diff.newSize>=0? diff.newSize : size,
				Math.max(peakSize, diff.newSize), resizeBytes + Math.max(0, diff.newSize)
			);
		}
		long readCost() throws IOException{
			return base.payloadSize() + patchBytes + resizeBytes + 4096L*(depth + 1) + 256L*parts;
		}
	}
	
	private record NewestChain(long uid, ChainInfo chain, byte[] contents){ }
	
	private final HashMap<String, NewestChain> newestChains = new HashMap<>();
	
	private final WeakHashMap<IOMap<Long, IOFrame>, WeakValueHashMap<Long, IOFrame>> cache = new WeakHashMap<>();
	
	private IOFrame cachedFrame(IOMap<Long, IOFrame> frames, long uid) throws IOException{
		IOFrame frame;
		synchronized(cache){
			frame = cache.computeIfAbsent(frames, e -> new WeakValueHashMap<>()).get(uid);
		}
		if(frame == null){
			frame = frames.get(uid);
			if(frame == null){
				throw new IOException("Missing diff base " + uid);
			}
			synchronized(cache){
				cache.computeIfAbsent(frames, e -> new WeakValueHashMap<>()).put(uid, frame);
			}
		}
		return frame;
	}
	
	private static final class RebuildCache{
		private record Key(String session, long uid){ }
		
		private final LinkedHashMap<Key, byte[]> entries = new LinkedHashMap<>(16, 0.75F, true);
		private       long                       bytes;
		
		synchronized byte[] get(String session, long uid){ return entries.get(new Key(session, uid)); }
		synchronized void put(String session, long uid, byte[] data, long budget){
			if(data.length>budget) return;
			
			var old = entries.put(new Key(session, uid), data);
			if(old != null){
				bytes -= old.length;
			}
			bytes += data.length;
			
			var it = entries.values().iterator();
			while(bytes>budget && it.hasNext()){
				bytes -= it.next().length;
				it.remove();
			}
		}
		
		synchronized void removeSession(String session){
			var it = entries.entrySet().iterator();
			while(it.hasNext()){
				var e = it.next();
				
				if(e.getKey().session.equals(session)){
					bytes -= e.getValue().length;
					it.remove();
				}
			}
		}
	}
	
	private final RebuildCache rebuilt = new RebuildCache();
	
	private static final class DependencyTree{
		private final HashMap<Long, Long>    under   = new HashMap<>();
		private final HashMap<Long, Integer> through = new HashMap<>();
		
		int weight(long uid){ return through.getOrDefault(uid, 1); }
		
		void add(long uid, Long base){
			through.put(uid, 1);
			if(base != null) under.put(uid, base);
			shift(base, 1);
		}
		
		void move(long uid, Long base){
			int count = weight(uid);
			shift(under.get(uid), -count);
			
			if(base == null) under.remove(uid);
			else under.put(uid, base);
			
			shift(base, count);
		}
		
		private void shift(Long from, int count){
			for(int steps = 0; from != null && steps<=under.size(); steps++){
				through.merge(from, count, Integer::sum);
				from = under.get(from);
			}
		}
	}
	
	private final HashMap<String, DependencyTree> dependencyTrees = new HashMap<>();
	
	private DependencyTree dependencyTree(String name, IOMap<Long, IOFrame> frames) throws IOException{
		var tree = dependencyTrees.get(name);
		if(tree != null) return tree;
		
		tree = new DependencyTree();
		var sequence = getFrameSequence(name);
		var order    = new long[Math.toIntExact(sequence.size())];
		
		for(int i = 0; i<order.length; i++){
			order[i] = sequence.get(i);
			if(cachedFrame(frames, order[i]) instanceof IOFrame.Diff diff){
				tree.under.put(order[i], diff.previousID);
			}
		}
		
		for(int i = order.length - 1; i>=0; i--){
			int count = tree.through.merge(order[i], 1, Integer::sum);
			var base  = tree.under.get(order[i]);
			if(base != null){
				tree.through.merge(base, count, Integer::sum);
			}
		}
		
		dependencyTrees.put(name, tree);
		return tree;
	}
	
	private byte[] rebuild(String session, IOMap<Long, IOFrame> frames, long uid, long budget) throws IOException{
		var diffs   = new ArrayList<IOFrame.Diff>();
		var visited = new HashSet<Long>();
		
		byte[] start;
		long   at = uid;
		wh:
		while(true){
			if(!visited.add(at)){
				throw new IOException("Cycle in stored diff chain at " + at);
			}
			start = rebuilt.get(session, at);
			if(start != null) break;
			
			var frame = cachedFrame(frames, at);
			switch(frame){
				case IOFrame.Full full -> {
					start = full.resolve(frames::get);
					rebuilt.put(session, at, start, budget);
					break wh;
				}
				case IOFrame.Diff diff -> {
					diffs.add(diff);
					at = diff.previousID;
				}
			}
		}
		
		var bytes = start;
		for(int i = diffs.size() - 1; i>=0; i--){
			bytes = diffs.get(i).applyTo(bytes, i != diffs.size() - 1);
		}
		
		if(!diffs.isEmpty()){
			rebuilt.put(session, uid, bytes, budget);
		}
		
		return bytes;
	}
	
	private ChainInfo chainInfo(IOMap<Long, IOFrame> frames, long uid) throws IOException{
		int  depth   = 0;
		long bytes   = 0, parts = 0, size = -1, peakSize = 0, resizeBytes = 0;
		var  visited = new HashSet<Long>();
		
		while(true){
			if(!visited.add(uid)){
				throw new IOException("Cycle in stored diff chain at " + uid);
			}
			var frame = cachedFrame(frames, uid);
			if(frame instanceof IOFrame.Full full){
				return new ChainInfo(
					full, depth, bytes, parts,
					size<0? full.payloadSize() : size, Math.max(peakSize, full.payloadSize()),
					resizeBytes
				);
			}
			var diff = (IOFrame.Diff)frame;
			if(size<0 && diff.newSize>=0){
				size = diff.newSize;
			}
			if(diff.newSize>=0){
				peakSize = Math.max(peakSize, diff.newSize);
				resizeBytes += diff.newSize;
			}
			try(var io = diff.partsBuff.io()){ bytes += io.getSize(); }
			parts += diff.parts.size();
			depth++;
			uid = diff.previousID;
		}
	}
	
	private record Candidate(long uid, ChainInfo chain, long cost){ }
	
	private record OptimizationJob(
		String name, int index, long epoch, IOFrame.Diff original, byte[] bytes, long oldCost, long storageLimit,
		List<Candidate> candidates, int weight
	){
		long netSavings(long cost, long stored, IdlePolicy idle){
			return (oldCost - cost)*weight - idle.readPerStoredByte()*Math.max(0, stored - storageLimit);
		}
	}
	private boolean quiet(IdlePolicy idle)                       { return !closed && ingestion.get() != 0 && clock.getAsLong() - lastIngest>=idle.idleMillis()*1_000_000L; }
	private boolean current(OptimizationJob job, IdlePolicy idle){ return ingestion.get() == job.epoch() && quiet(idle); }
	private void status(String state){
		var old = optimizationStatus;
		optimizationStatus = new OptimizationStatus(state, old.inspected(), old.rewritten(), old.estimatedSavings(), old.error());
	}
	private void advance(String name, int index, boolean rewritten, long saved){
		optimizationCursors.remove(name);
		optimizationCursors.put(name, index + 1);
		var old = optimizationStatus;
		optimizationStatus = new OptimizationStatus("Optimizing", old.inspected() + 1, old.rewritten() + (rewritten? 1 : 0), old.estimatedSavings() + saved, "");
	}
	
	/**
	 * One bounded slice. CPU comparisons happen outside the database lock.
	 * Job preparation runs as several short lock sections (pick, chain walk, sampling,
	 * one section per candidate walk, frame resolve) instead of one exclusive prep hold:
	 * the total optimization pass may run arbitrarily long at idle time, but a concurrent
	 * frame read never waits for more than a single section. Each section also rechecks
	 * the slice deadline so the pass yields even when individual steps are slow.
	 */
	void optimizeIdleSlice(IdlePolicy idle) throws IOException{
		if(!quiet(idle)){
			status("Waiting for " + idle.idleMillis() + " ms without ingestion");
			return;
		}
		
		long deadline = System.nanoTime() + idle.sliceMillis()*1_000_000L;
		while(quiet(idle) && System.nanoTime()<deadline){
			String               name;
			int                  index;
			long                 epoch;
			IOMap<Long, IOFrame> jobFrames;
			IOList<Long>         sequence;
			IOFrame.Diff         jobDiff;
			
			if(!tryLock("optimize pick")){
				return;
			}
			try{
				if(!quiet(idle)) return;
				if(optimizationCursors.isEmpty()){
					status("Idle pass complete");
					return;
				}
				
				var entry = optimizationCursors.entrySet().iterator().next();
				name = entry.getKey();
				index = entry.getValue();
				
				sequence = getFrameSequence(name);
				if(index>=sequence.size()){
					optimizationCursors.remove(name);
					optimizedUpTo.put(name, index);
					continue;
				}
				
				epoch = ingestion.get();
				jobFrames = getFrames(name);
				if(!(jobFrames.get(sequence.get(index)) instanceof IOFrame.Diff d)){
					advance(name, index, false, 0);
					continue;
				}
				
				jobDiff = d;
			}finally{ unlock(); }
			
			ChainInfo chain;
			long      oldCost;
			int       weight;
			if(!tryLock("optimize chain " + name + " #" + jobDiff.uid)){
				return;
			}
			try{
				if(ingestion.get() != epoch || !quiet(idle)) return;
				chain = chainInfo(jobFrames, jobDiff.uid);
				oldCost = chain.readCost();
				weight = dependencyTree(name, jobFrames).weight(jobDiff.uid);
			}finally{
				unlock();
			}
			if(chain.peakSize()>idle.workingBytes()/6){
				if(!tryLock("optimize advance " + name)) return;
				try{
					advance(name, index, false, 0);
				}finally{
					unlock();
				}
				continue;
			}
			
			List<Long> choices;
			if(!tryLock("optimize sample " + name + " #" + index)) return;
			try{
				if(ingestion.get() != epoch || !quiet(idle)) return;
				// Geometric samples cover recent history and distant checkpoints without a full scan
				var sampled = new LinkedHashSet<Long>();
				sampled.add(chain.base().uid());
				for(int dist = 1; dist<=index && sampled.size()<16; dist = dist>Integer.MAX_VALUE/2? Integer.MAX_VALUE : dist*2){
					sampled.add(sequence.get(index - dist));
					if(dist == Integer.MAX_VALUE) break;
				}
				sampled.add(sequence.get(0));
				choices = List.copyOf(sampled);
			}finally{
				unlock();
			}
			
			var candidates = new ArrayList<Candidate>();
			for(long uid : choices){
				if(uid == jobDiff.previousID) continue;
				if(System.nanoTime()>=deadline || ingestion.get() != epoch || !quiet(idle)) return;
				if(!tryLock("optimize candidate chain " + name + " #" + uid)) return;
				try{
					if(ingestion.get() != epoch || !quiet(idle)) return;
					var candidate = chainInfo(jobFrames, uid);
					if(candidate.peakSize()<=idle.workingBytes()/6 && candidate.depth()<policy.maxDepth())
						candidates.add(new Candidate(uid, candidate, candidate.readCost()));
				}finally{ unlock(); }
			}
			// Kept in sample order, nearest frames first: they give the smallest diffs, so a slice deadline cuts the least
			// promising ones. Read cost alone said little about the diff a candidate would give.
			if(candidates.size()>idle.candidates()){
				candidates.subList(idle.candidates(), candidates.size()).clear();
			}
			
			long   storedSize;
			byte[] bytes;
			if(!tryLock("optimize resolve " + name + " #" + jobDiff.uid)) return;
			try{
				if(ingestion.get() != epoch || !quiet(idle)) return;
				try(var io = jobDiff.partsBuff.io()){
					storedSize = io.getSize() + 8L*jobDiff.parts.size() + 12;
				}
				bytes = rebuild(name, jobFrames, jobDiff.uid, idle.workingBytes());
			}finally{
				unlock();
			}
			long storageLimit = Math.max(storedSize + 64, storedSize*idle.maxStoredPercent()/100);
			OptimizationJob job = new OptimizationJob(
				name, index, epoch, jobDiff, bytes, oldCost, storageLimit, List.copyOf(candidates), weight
			);
			long                       bestCost = job.oldCost();
			long                       bestNet  = 0;
			Candidate                  best     = null;
			FrameUtils.FrameDiffResult bestDiff = null;
			boolean                    full     = false;
			long                       fullCost = job.bytes().length + 4096L;
			long                       fullNet  = job.netSavings(fullCost, job.bytes().length, idle);
			if(fullCost<bestCost && fullNet>bestNet){
				bestCost = fullCost;
				bestNet = fullNet;
				full = true;
			}
			for(var candidate : job.candidates()){
				if(!current(job, idle) || System.nanoTime()>=deadline) break;
				byte[] base;
				if(!tryLock("optimize candidate resolve " + job.name() + " #" + candidate.uid())) return;
				try{
					if(!current(job, idle)) return;
					base = rebuild(job.name(), getFrames(job.name()), candidate.uid(), idle.workingBytes());
				}finally{ unlock();
				}
				var  diff       = FrameUtils.computeDiff(base, job.bytes());
				long patchBytes = 0;
				for(var part : diff.blocks()){
					patchBytes += part.data().length;
				}
				if(candidate.chain().patchBytes() + patchBytes>policy.byteBudget(job.bytes().length) ||
				   candidate.chain().parts() + diff.blocks().length>policy.maxParts()){
					continue;
				}
				
				long cost = candidate.cost() + patchBytes + 4096 + 256L*diff.blocks().length +
				            (diff.newSize().isPresent()? job.bytes().length : 0);
				long net  = job.netSavings(cost, FrameUtils.diffCost(diff.blocks()), idle);
				
				if(cost<job.oldCost() && net>bestNet){
					if(!Arrays.equals(job.bytes(), FrameUtils.applyDiff(base, diff.blocks(), diff.newSize().orElse(-1)))){
						throw new IOException("Idle rebase verification failed: " + job.original().uid);
					}
					
					best = candidate;
					bestDiff = diff;
					bestCost = cost;
					bestNet = net;
					full = false;
				}
			}
			
			if(!tryLock("optimize commit " + job.name())){
				return;
			}
			try{
				if(!current(job, idle)) return;
				var frames = getFrames(job.name());
				var stored = frames.get(job.original().uid);
				
				if(!(stored instanceof IOFrame.Diff original) || original.previousID != job.original().previousID){
					return;
				}
				boolean replace = bestNet>0 && bestCost*100<=job.oldCost()*(100 - idle.minGainPercent());
				if(replace){
					IOFrame replacement;
					Blob    allocation;
					if(full){
						allocation = newSyncBlob(job.bytes().length);
						allocation.set(job.bytes());
						replacement = new IOFrame.Full(
							original.uid, allocation, original.writes(), original.stacktrace(), original.writeIntervalNanos()
						);
					}else{
						var parts = storeParts(bestDiff.blocks());
						allocation = parts.blob();
						replacement = new IOFrame.Diff(
							parts.parts(), allocation, original.uid, best.uid(),
							bestDiff.newSize().orElse(-1),
							original.writes(), original.stacktrace(), original.writeIntervalNanos()
						);
					}
					try{
						synchronized(cache){
							var bucket = cache.get(frames);
							if(bucket != null) {
								bucket.remove(original.uid);
							}
						}
						frames.put(original.uid, replacement);
					}catch(IOException|RuntimeException e){
						allocation.free();
						throw e;
					}
					var tree = dependencyTrees.get(job.name());
					if(tree != null) {
						tree.move(original.uid, full? null : best.uid());
					}
					
					newestChains.remove(job.name());
					layoutVersion.incrementAndGet();
				}
				advance(job.name(), job.index(), replace, replace? (job.oldCost() - bestCost)*job.weight() : 0);
			}finally{ unlock();
			}
		}
	}
	
	private Blob newSyncBlob(long capacity) throws IOException{
		Blob blob;
		lock("blob alloc " + capacity);
		try{
			blob = Blob.request(cluster, capacity);
			blob.io(io -> io.setSize(capacity));
		}finally{
			unlock();
		}
		return blob;
	}
	
	private long store(String name, IOFrame ioFrame) throws IOException{
		lock("storeFrame " + name + " uid:" + ioFrame.uid());
		try{
			IOMap<Long, IOFrame> frames   = getFrames(name);
			IOList<Long>         sequence = getFrameSequence(name);
			
			frames.put(ioFrame.uid(), ioFrame);
			sequence.add(ioFrame.uid());
			var tree = dependencyTrees.get(name);
			if(tree != null){
				tree.add(ioFrame.uid(), ioFrame instanceof IOFrame.Diff diff? diff.previousID : null);
			}
			return sequence.size();
		}finally{
			unlock();
		}
	}
	private static List<IOFrame.Range> rangeSetToIO(IPC.RangeSet writes){
		var ss     = writes.startsSizes();
		var ranges = new ArrayList<IOFrame.Range>(ss.length/2);
		
		for(int i = 0; i<ss.length; i += 2){
			ranges.add(new IOFrame.Range(ss[i], ss[i + 1]));
		}
		
		return ranges;
	}
	
	public void clear(String name) throws IOException{
		noteIngest();
		lock("clear " + name);
		try{
			cluster.roots().drop("F" + name);
			cluster.roots().drop("S" + name);
			
			optimizationCursors.remove(name);
			optimizedUpTo.remove(name);
			rebuilt.removeSession(name);
			dependencyTrees.remove(name);
			newestChains.remove(name);
			layoutVersion.incrementAndGet();
		}finally{
			unlock();
		}
	}
	
	public IPC.FullFrame resolve(String name, long uid) throws IOException{
		lock("resolve " + name + " uid:" + uid);
		try{
			IOMap<Long, IOFrame> frames = getFrames(name);
			
			var frame = frames.get(uid);
			if(frame == null){
				return null;
			}
			
			lockPhase("reconstruct");
			var data = frame.resolve(frames::get);
			
			long[] startsSizes = new long[frame.writes().size()*2];
			var    writes      = frame.writes();
			for(int i = 0; i<writes.size(); i++){
				var r = writes.get(i);
				startsSizes[i*2] = r.start;
				startsSizes[i*2 + 1] = r.size;
			}
			
			return new IPC.FullFrame(frame.uid(), data, new IPC.RangeSet(startsSizes), frame.stacktrace(), frame.writeIntervalNanos());
		}finally{
			unlock();
		}
	}
	
	public IPC.FullFrame resolveIndex(String name, int index) throws IOException{
		lock("resolveIndex " + name + " #" + index);
		try{
			var sequence = getFrameSequence(name);
			if(index<1 || index>sequence.size()) return null;
			return resolve(name, sequence.get(index - 1));
		}finally{ unlock();
		}
	}
	
	private IOMap<Long, IOFrame> getFrames(String name) throws IOException{
		return cluster.roots().request("F" + name, IOMap.class, Long.class, IOFrame.class);
	}
	private IOList<Long> getFrameSequence(String name) throws IOException{
		return cluster.roots().request("S" + name, IOList.class, long.class);
	}
	
	public FrameDependencies.Reconstruction measureReconstruction(String name, int index) throws IOException{
		lock("measureReconstruction " + name + " #" + index);
		try{
			long start = System.nanoTime();
			var  frame = resolveIndex(name, index);
			if(frame == null) throw new IOException("Frame not found: " + index);
			return new FrameDependencies.Reconstruction(frame.uid(), frame.data().length, System.nanoTime() - start);
		}finally{ unlock();
		}
	}
	
	public List<FrameDependencies.Frame> dependencies(String name) throws IOException{
		lock("dependencies " + name);
		try{
			var sequence = getFrameSequence(name);
			var frames   = getFrames(name);
			var result   = new ArrayList<FrameDependencies.Frame>();
			for(int i = 0; i<sequence.size(); i++){
				var frame = frames.get(sequence.get(i));
				switch(frame){
					case IOFrame.Full full -> result.add(new FrameDependencies.Frame(
						i + 1, full.uid(), null, full.payloadSize(), 0, -1)
					);
					case IOFrame.Diff diff -> {
						try(var io = diff.partsBuff.io()){
							result.add(new FrameDependencies.Frame(
								i + 1, diff.uid, diff.previousID, io.getSize(), diff.parts.size(), diff.newSize)
							);
						}
					}
				}
			}
			return List.copyOf(result);
		}finally{ unlock();
		}
	}
	
	public DBLogConnection.Session.SessionStats sequenceInfo(String name) throws IOException{
		lock("sequenceInfo " + name);
		try{
			var sequence = getFrameSequence(name);
			if(sequence == null || sequence.isEmpty()){
				return new DBLogConnection.Session.SessionStats(0, -1);
			}
			return new DBLogConnection.Session.SessionStats(sequence.size(), sequence.getLast());
		}finally{
			unlock();
		}
	}
}
