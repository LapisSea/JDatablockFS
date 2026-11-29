package com.lapissea.dfs.inspect.display.grid;

import com.lapissea.dfs.MagicID;
import com.lapissea.dfs.Utils;
import com.lapissea.dfs.core.Cluster;
import com.lapissea.dfs.core.DataProvider;
import com.lapissea.dfs.core.chunk.Chunk;
import com.lapissea.dfs.core.chunk.FreeChunk;
import com.lapissea.dfs.core.chunk.PhysicalExtent;
import com.lapissea.dfs.inspect.SessionSetView;
import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.inspect.display.grid.read.BitMergerInspectRead;
import com.lapissea.dfs.inspect.display.grid.read.FieldInspectRead;
import com.lapissea.dfs.inspect.display.primitives.Geometry;
import com.lapissea.dfs.inspect.display.primitives.IndexBuilder;
import com.lapissea.dfs.inspect.display.primitives.Path;
import com.lapissea.dfs.inspect.display.primitives.VertexBuilder;
import com.lapissea.dfs.inspect.display.renderers.ByteGridRender;
import com.lapissea.dfs.inspect.display.renderers.MsdfFontRender;
import com.lapissea.dfs.inspect.display.renderers.MultiRendererBuffer;
import com.lapissea.dfs.inspect.display.renderers.PrimitiveBuffer;
import com.lapissea.dfs.inspect.display.vk.DrawUtilsVK;
import com.lapissea.dfs.io.bit.BitUtils;
import com.lapissea.dfs.io.instancepipe.FixedStructPipe;
import com.lapissea.dfs.io.instancepipe.StructPipe;
import com.lapissea.dfs.objects.ChunkPointer;
import com.lapissea.dfs.objects.Reference;
import com.lapissea.dfs.objects.text.AutoText;
import com.lapissea.dfs.tools.ColorUtils;
import com.lapissea.dfs.tools.DrawUtils;
import com.lapissea.dfs.tools.DrawUtils.Range;
import com.lapissea.dfs.tools.utils.NanoClock;
import com.lapissea.dfs.type.GenericContext;
import com.lapissea.dfs.type.IOInstance;
import com.lapissea.dfs.type.MemoryWalker;
import com.lapissea.dfs.type.field.IOField;
import com.lapissea.iterableplus.IterableIntPP;
import com.lapissea.iterableplus.Iters;
import com.lapissea.iterableplus.Match;
import com.lapissea.iterableplus.Match.Some;
import com.lapissea.util.TextUtil;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.IntPredicate;

public class GridScene{
	
	public record Pointer(long from, long to, int size, Col color, String message, float widthFactor, StructKey target){
		public Pointer(long from, long to, int size, Col color, String message, float widthFactor){
			this(from, to, size, color, message, widthFactor, null);
		}
	}
	
	public record StructKey(long ptr, long offset){ }
	
	private record StructVisual(List<Range> ranges, Col color){ }
	
	public final RangeMessageSpace messages = new RangeMessageSpace();
	public final RangeMessageSpace errors   = new RangeMessageSpace();
	
	public final PrimitiveBuffer          buffer;
	public final SessionSetView.FrameData frameData;
	public final GridUtils.ByteGridSize   gridSize;
	private      boolean                  drawAllPointers = true;
	
	private final ArrayList<Pointer> pointers = new ArrayList<>();
	
	private record ChunkVisual(long start, long headerEnd, long usedEnd, long end, long next, boolean free){ }
	
	private final TreeMap<Long, ChunkVisual>   chunks        = new TreeMap<>();
	private final HashMap<Long, List<Pointer>> chunkPointers = new HashMap<>();
	
	private final HashMap<StructKey, StructVisual> structs = new HashMap<>();
	
	public record StructCard(StructKey key, List<Range> ranges, Col color, int depth, MultiRendererBuffer.TokenBuilder content,
	                         List<StructCard> inline){
		
		boolean contains(StructCard other){
			
			for(var r : other.ranges){
				boolean inside = false;
				
				for(var mine : ranges){
					if(r.from()>=mine.from() && r.to()<=mine.to()){
						inside = true;
						break;
					}
				}
				
				if(!inside) return false;
			}
			
			return true;
		}
	}
	
	private final HashMap<StructKey, StructCard> cards     = new HashMap<>();
	private final ArrayList<StructSpan>          cardSpans = new ArrayList<>();
	private       int                            cardDepth;
	private       StructCard                     capturing;
	
	private final class SceneOut implements PrimitiveBuffer{
		private PrimitiveBuffer card;
		
		@Override
		public void withMinimumBytePixels(float minimum, Runnable render){
			var card = this.card;
			if(card == null){
				buffer.withMinimumBytePixels(minimum, render);
			}else{
				buffer.withMinimumBytePixels(minimum, () -> card.withMinimumBytePixels(minimum, render));
			}
		}
		@Override
		public FontRednerer getFontRender(){ return buffer.getFontRender(); }
		
		@Override
		public void renderMeshes(List<Geometry.IndexedMesh> meshes){
			buffer.renderMeshes(meshes);
			if(card != null) card.renderMeshes(meshes);
		}
		
		@Override
		public void renderLines(List<? extends Path> paths){
			buffer.renderLines(paths);
			if(card != null) card.renderLines(paths);
		}
		
		@Override
		public void renderFont(List<MsdfFontRender.StringDraw> strings){
			buffer.renderFont(strings);
			if(card != null) card.renderFont(strings);
		}
		
		@Override
		public void renderBytes(long dataOffset, byte[] data, Iterable<ByteGridRender.DrawRange> ranges, Iterable<ByteGridRender.IOEvent> ioEvents){
			buffer.renderBytes(dataOffset, data, ranges, ioEvents);
			if(card != null) card.renderBytes(dataOffset, data, ranges, ioEvents);
		}
		
		@Override
		public int tokenCount(){ return buffer.tokenCount(); }
		@Override
		public Iterable<TokenSet> tokens(){ return buffer.tokens(); }
	}
	
	private final SceneOut                          out              = new SceneOut();
	private final HashMap<StructKey, List<Pointer>> pointersByTarget = new HashMap<>();
	
	private record StructSpan(Range range, StructKey key){ }
	
	private final ArrayList<StructSpan> referencedSpans = new ArrayList<>();
	
	private final long   dataSize;
	private final BitSet filled;
	
	private DataProvider dataProvider;
	
	public final Instant createTime = NanoClock.now();
	public final Object  id         = new Object();
	
	public GridScene(PrimitiveBuffer buffer, SessionSetView.FrameData frameData, GridUtils.ByteGridSize gridSize){
		this.buffer = buffer;
		this.frameData = frameData;
		this.gridSize = gridSize;
		
		try{
			dataSize = frameData.contents().getIOSize();
		}catch(IOException e){
			throw new RuntimeException("Failed to get data size", e);
		}
		filled = new BitSet(Math.toIntExact(dataSize));
	}
	
	public GridScene drawAllPointers(boolean draw){
		drawAllPointers = draw;
		return this;
	}
	
	private class FaultTolerantChunkWalker{
		
		long pointer    = MagicID.size();
		long errorStart = -1, errorEnd = -1;
		Throwable error;
		
		private void run() throws IOException{
			while(pointer<dataSize){
				PhysicalExtent extent;
				try{
					extent = PhysicalExtent.read(dataProvider, ChunkPointer.of(pointer));
				}catch(IOException|RuntimeException e){
					if(error == null){
						error = e;
						errorStart = pointer;
					}
					errorEnd = ++pointer;
					continue;
				}
				flushError();
				try{
					
					var range = new Range(extent.getPtr().getValue(), extent.dataEnd());
					var next  = extent instanceof FreeChunk free? free.getNextPtr() : ((Chunk)extent).getNextPtr();
					chunks.put(pointer, new ChunkVisual(pointer, pointer + extent.getHeaderSize(), extent instanceof Chunk chunk? Math.min(chunk.dataEnd(), chunk.dataStart() + chunk.getSize()) : pointer + extent.getHeaderSize(), extent.dataEnd(), next.getValue(), extent instanceof FreeChunk));
					
					if(extent instanceof FreeChunk free){
						var headerEnd    = pointer + free.getHeaderSize();
						var headerRange  = new Range(pointer, headerEnd - Long.BYTES);
						var pointerRange = new Range(headerEnd - Long.BYTES, headerEnd);
						var headerColor  = Col.ORANGE.mix(Col.WHITE, 0.25F).a(0.5F);
						var pointerColor = Col.ORANGE.mix(Col.WHITE, 0.65F).a(0.5F);
						
						drawByteRangesForced(List.of(headerRange), headerColor, true);
						drawByteRangesForced(List.of(pointerRange), pointerColor, true);
						
						drawByteRanges(List.of(new Range(headerEnd, free.dataEnd())), Col.ORANGE.darker().a(0.5F), false, false);
						
						outlineByteRange(gridSize, headerColor, headerRange, gridSize.byteSize()/32);
						outlineByteRange(gridSize, pointerColor, pointerRange, gridSize.byteSize()/32);
						
						messages.addOutline("Free chunk: " + free, range, Col.ORANGE.a(0.5F), 2);
						messages.addOutline("Free extent header: " + free.totalSize() + " bytes", headerRange, headerColor, 2);
						messages.addOutline("Next free chunk: " + free.getNextPtr(), pointerRange, pointerColor, 2);
						
						if(!free.getNextPtr().isNull()){
							recordPointer(pointerRange.from(), free.getNextPtr().getValue(), Long.BYTES, pointerColor, "Next free chunk", 1);
						}
						
					}else{
						messages.addOutline("Hovered chunk: " + extent, range, Col.CYAN.darker(), 2);
						annotateStruct(Chunk.PIPE, DataPos.from(extent.getPtr()), null, extent + "");
					}
				}catch(IOException|RuntimeException e){
					showFailure("Extent annotations", DataPos.Sized.ofRange(pointer, extent.getHeaderSize()), e);
				}
				pointer = extent.dataEnd();
			}
			flushError();
		}
		
		private void flushError() throws IOException{
			if(errorStart == -1) return;
			
			var range = new Range(errorStart, errorEnd);
			showFailure("Unreadable physical extent", new DataPos.Sized(ChunkPointer.NULL, range), error);
			
			errorStart = errorEnd = -1;
			error = null;
		}
		
	}
	
	public void build() throws IOException{
		startDataProvider();
		if(dataSize>0){
			outlineByteRange(gridSize, Col.WHITE, Range.fromSize(0, Math.min(dataSize, MagicID.size())), gridSize.byteSize()/32);
		}
		
		new FaultTolerantChunkWalker().run();
		
		if(dataProvider instanceof Cluster cluster){
			
			var     referenced           = new HashSet<Long>();
			boolean referenceStatusKnown = false;
			try{
				var rootWalk = cluster.rootWalker(MemoryWalker.PointerRecord.of(ref -> {
					if(ref.isNull()) return;
					
					var chunk = chunks.get(ref.getPtr().getValue());
					while(chunk != null && referenced.add(chunk.start())){
						chunk = chunk.next() == 0? null : chunks.get(chunk.next());
					}
				}), true);
				
				var root     = rootWalk.getRoot();
				var rootPipe = FixedStructPipe.of(root.getClass());
				
				annotateStruct(rootPipe, new DataPos(cluster.getFirstChunk().getPtr(), 0), null, "Root");
				
				try{
					rootWalk.walk();
					referenceStatusKnown = true;
				}catch(IOException|RuntimeException ignored){
					// A branch failure does not invalidate the root or establish unreachability.
				}
			}catch(IOException|RuntimeException e){
				var rootChunk = chunks.get((long)MagicID.size());
				showFailure(
					"Database root traversal",
					DataPos.Sized.ofRange(rootChunk == null? MagicID.size() : rootChunk.headerEnd(),
					                      rootChunk == null? 1 : Math.max(1, rootChunk.usedEnd() - rootChunk.headerEnd())),
					e
				);
			}
			for(var chunk : chunks.values()){
				if(chunk.free()) continue;
				
				boolean reachable = referenced.contains(chunk.start());
				var     used      = reachable || !referenceStatusKnown? Col.LIGHT_GRAY.mul(0.5F).a(0.7F) : Col.BLUE.mul(0.6F).a(0.35F);
				var     unused    = reachable || !referenceStatusKnown? Col.LIGHT_GRAY.a(0.25F) : Col.BLUE.mul(0.5F).a(0.15F);
				
				drawByteRanges(List.of(new Range(chunk.headerEnd(), chunk.usedEnd())), used, true, false);
				drawByteRanges(List.of(new Range(chunk.usedEnd(), chunk.end())), unused, false, false);
				
				if(!reachable){
					messages.add(referenceStatusKnown? "Unreferenced chunk" : "Reference status unavailable", new Range(chunk.start(), chunk.end()));
				}
				messages.add("Unused capacity", new Range(chunk.usedEnd(), chunk.end()));
			}
		}
		
		drawByteRanges(List.of(new Range(0, frameData.contents().getIOSize())), Col.LIGHT_GRAY, true, false);
		out.renderBytes(
			0, null,
			List.of(),
			Iters.from(frameData.writes()).map(r -> new ByteGridRender.IOEvent((int)r.start, (int)r.end(), ByteGridRender.IOEvent.Type.WRITE))
		);
		
		for(Pointer pointer : pointers){
			if(drawAllPointers) GridPresentation.renderPointer(out, gridSize, pointer, GridPresentation.Emphasis.NONE, 1);
			
			var source = chunks.floorEntry(pointer.from());
			if(pointer.target() != null) pointersByTarget.computeIfAbsent(pointer.target(), ignored -> new ArrayList<>()).add(pointer);
			if(source != null && pointer.from()<source.getValue().end()){
				chunkPointers.computeIfAbsent(source.getKey(), ignored -> new ArrayList<>()).add(pointer);
			}
		}
		pointers.trimToSize();
		
		for(var target : pointersByTarget.keySet()){
			var struct = structs.get(target);
			if(struct == null) continue;
			
			for(var range : struct.ranges()){
				referencedSpans.add(new StructSpan(range, target));
			}
		}
		
		referencedSpans.trimToSize();
	}
	
	private void startDataProvider() throws IOException{
		var source = frameData.contents().asReadOnly();
		try{
			frameData.contents().io(MagicID::read);
			dataProvider = DataProvider.newVerySimpleProvider(source);
			
			drawByteRanges(List.of(new Range(0, MagicID.size())), Col.BLUE, false, true);
			
			var byteBae = new MsdfFontRender.StringDraw(
				gridSize.byteSize(), new Col(0.1F, 0.3F, 1, 1), StandardCharsets.UTF_8.decode(MagicID.get()).toString(), 0, 0
			);
			
			if(stringDrawIn(byteBae, gridSize.findBestRectScaled(Range.fromSize(0, MagicID.size())), false) instanceof Some(var str)){
				out.renderFont(str, str.withOutline(Col.BLACK, 1F));
			}
			
			messages.addOutline(
				"The magic ID that identifies this as a DFS database: " + StandardCharsets.UTF_8.decode(MagicID.get()),
				new Range(0, MagicID.size()),
				Col.BLUE, 3
			);
			
			try{
				dataProvider = new Cluster(source);
			}catch(IOException|RuntimeException e){
				var damaged = DataPos.Sized.ofRange(MagicID.size(), 1);
				try{
					if(PhysicalExtent.read(dataProvider, ChunkPointer.of(MagicID.size())) instanceof Chunk rootChunk){
						damaged = DataPos.Sized.ofRange(rootChunk.dataStart(), Math.max(1, rootChunk.getSize()));
					}
				}catch(IOException|RuntimeException ignored){ }
				
				showFailure("Database metadata", damaged, e);
			}
			return;
		}catch(IOException ignore){
			messages.add("Does not have valid magic ID", new Range(0, dataSize));
		}
		
		dataProvider = DataProvider.newVerySimpleProvider(source);
		
		var bytes = new byte[(int)Math.min(dataSize, MagicID.size())];
		try{
			frameData.contents().read(0, bytes);
			
			IntPredicate isValidMagicByte = i -> dataSize>i && MagicID.get(i) == bytes[i];
			drawBytes(Iters.range(0, MagicID.size()).filter(isValidMagicByte), Col.BLUE, true, true);
			drawBytes(Iters.range(0, MagicID.size()).filter(isValidMagicByte.negate()), Col.RED, true, true);
		}catch(IOException e){
			drawByteRanges(List.of(new Range(0, MagicID.size())), Col.RED, false, true);
		}
	}
	
	private <T extends IOInstance<T>> void annotateStruct(StructPipe<T> pipe, DataPos pos, GenericContext context, String path) throws IOException{
		var           typeHash = pipe.getType().getFullName().hashCode();
		StructPipe<?> readPipe = pipe.getType().needsBuilderObj()? pipe.getBuilderPipe() : pipe;
		
		annotateReadRes(FieldReader.readFields(dataProvider, readPipe, pos, context, path), typeHash);
	}
	
	private <T extends IOInstance<T>> void annotateReadRes(FieldReader.ResSet<T> info, int typeHash) throws IOException{
		if(info.value() != null && info.pos().size()>0){
			var ranges = info.pos().toAbsoluteRanges(dataProvider).toList();
			var suffix = info.failures().isEmpty()? "" : " (partially decoded)";
			var value  = info.value();
			
			String msg        = FieldReader.structName(value) + suffix;
			var    detail     = new RangeMessageSpace.Detail(() -> FieldReader.displayString(value) + suffix);
			var    background = ColorUtils.makeCol(typeHash, "").a(0.6F);
			
			messages.addMultiRangeOutline(msg, detail, background, 2, ranges);
			
			var key = structKey(new DataPos(info.pos().ptr(), info.pos().range().from()), false);
			structs.putIfAbsent(key, new StructVisual(ranges, background));
			
			if(!cards.containsKey(key)){
				var card = new StructCard(
					key, ranges, background, cardDepth,
					new MultiRendererBuffer.TokenBuilder(out.getFontRender(), gridSize),
					new ArrayList<>()
				);
				
				cards.put(key, card);
				for(var range : ranges){
					cardSpans.add(new StructSpan(range, key));
				}
				
				var outer = capturing;
				if(outer != null && outer.contains(card)){
					outer.inline().add(card);
				}
				
				capturing = card;
				out.card = card.content();
				cardDepth++;
				
				try{
					annotateFields(info, typeHash);
				}finally{
					cardDepth--;
					capturing = outer;
					out.card = outer == null? null : outer.content();
				}
				
				return;
			}
		}
		
		annotateFields(info, typeHash);
	}
	
	private <T extends IOInstance<T>> void annotateFields(FieldReader.ResSet<T> info, int typeHash) throws IOException{
		for(var rf : info.fields()){
			try{
				var col = ColorUtils.makeCol(typeHash, rf.field());
				
				if(rf.value() instanceof BitMergerInspectRead.Value<?> bitValues){
					for(var bit : bitValues.values()){
						var bCol = ColorUtils.makeCol(typeHash, bit.f());
						annotateBitField(bit.val(), bit.f(), bCol, bit.offset(), bit.size(), rf.pos().withoutSize(), info);
					}
					continue;
				}
				
				annotateByteField(rf, col, info);
				annotateElements(rf, col);
				
				if(rf.field().getName().equals("firstFreeChunk") &&
				   info.value().getClass().getName().equals("com.lapissea.dfs.core.Cluster$Metadata") &&
				   
				   rf.value() instanceof Number head && head.longValue() != 0){
					
					var from = rf.pos().absoluteFrom(dataProvider);
					recordPointer(from, head.longValue(), Math.toIntExact(rf.pos().size()), Col.ORANGE, "First free chunk", 1);
				}
				
				var reference = rf.reference();
				if(reference != null){
					var failed = !reference.value().failures().isEmpty();
					recordPointer(reference, failed? Col.RED : col.a(0.5F), rf.field().toShortString());
					
					if(failed) for(var failure : reference.value().failures()){
						showFailure("Reference " + rf.field().toShortString(), reference.origin().size() == 0? rf.pos() : reference.origin(), failure.error());
					}
					
					var refInfo     = reference.value();
					var refTypeHash = reference.type().getName().hashCode();
					
					annotateReadRes(refInfo, refTypeHash);
				}
			}catch(IOException|RuntimeException e){
				showFailure("Field annotations: " + rf.field().toShortString(), rf.pos(), e);
			}
		}
		for(var failure : info.failures()){
			showFailure("Failed to read " + failure.path(), failure.pos(), failure.error());
		}
	}
	
	private void showFailure(String context, DataPos.Sized pos, Throwable error) throws IOException{
		if(dataSize == 0) return;
		
		List<Range> ranges;
		try{
			ranges = pos.toAbsoluteRanges(dataProvider).toList();
		}catch(RuntimeException e){
			var  chunk  = chunks.get(pos.ptr().getValue());
			long start  = Math.clamp(chunk == null? pos.ptr().getValue() : chunk.headerEnd(), 0, dataSize - 1);
			long offset = Math.clamp(pos.range().from(), 0, dataSize - start - 1);
			
			ranges = List.of(Range.fromSize(start + offset, 1));
		}
		
		for(var range : ranges){
			long from    = Math.clamp(range.from(), 0, dataSize - 1);
			long to      = Math.clamp(range.to(), from + 1, dataSize);
			var  bounded = new Range(from, to);
			
			drawByteRangesForced(List.of(bounded), Col.RED.a(0.7F), true);
			outlineByteRange(gridSize, Col.RED, bounded, gridSize.byteSize()/32);
			
			messages.addOutline(context + " at " + pos + ": " + error, bounded, Col.RED, 3);
			errors.add(context + " at " + pos + "\n" + Utils.errToStackTrace(error), bounded);
		}
	}
	
	private <T extends IOInstance<T>, V> void annotateByteField(FieldReader.Res<T, V> rf, Col col, FieldReader.ResSet<T> owner) throws IOException{
		if(rf.pos().size() == 0) return;
		
		IOField<T, V> field = rf.field();
		
		Range bestRange = new Range(0, 0);
		Range lastRange = null;
		
		var name = field.toShortString();
		if(rf.reference() != null) name += " @ " + referenceOffset(rf.reference().ref());
		
		String value, shortValue;
		V      rfVal = rf.value();
		
		try{
			value = rfVal instanceof IOInstance<?> inst? FieldReader.structName(inst) : field.instanceToString(owner.ioPool(), owner.value(), false).orElse(null);
			shortValue = value == null || rfVal instanceof IOInstance<?>? value : field.instanceToString(owner.ioPool(), owner.value(), true).orElse(value);
		}catch(RuntimeException e){
			value = shortValue = rfVal == null? "null" : rfVal.getClass().getSimpleName() + " (partially decoded)";
		}
		
		if(owner.value() instanceof AutoText text && field.getType() == byte[].class){
			value = text.getData();
			shortValue = TextUtil.toShortString(value);
		}
		
		var message     = name + ": " + (value == null? TextUtil.toString(rfVal) : value);
		var messageName = name;
		var detail = rfVal instanceof IOInstance<?>?
		             new RangeMessageSpace.Detail(() -> messageName + ": " + FieldReader.displayString(rfVal)) :
		             null;
		
		var ranges = rf.pos().toAbsoluteRanges(dataProvider).toList();
		messages.addMultiRangeOutline(message, detail, col.mix(Col.WHITE, 0.2F).a(1), 2, ranges);
		
		if(rf.inner() != null){
			annotateReadRes(rf.inner(), col.hashCode());
			return;
		}
		
		for(Range rng : ranges){
			if(bestRange.size()<gridSize.bytesPerRow()){
				var contiguousRange = DrawUtils.findBestContiguousRange(gridSize.bytesPerRow(), rng);
				if(bestRange.size()<contiguousRange.size()){
					bestRange = contiguousRange;
				}
			}
			
			if(lastRange != null){
				recordPointer(lastRange.to() - 1, rng.from(), 0, col, field.toString(), 1F);
			}
			
			lastRange = rng;
			drawAnnotation(List.of(rng), col);
		}
		
		var infoRect = gridSize.findBestRectScaled(ranges);
		if(infoRect == null) return;
		
		renderFieldLabel(infoRect, col, name, value, shortValue);
	}
	
	private void renderFieldLabel(GridRect area, Col color, String name, String value, String shortValue){
		GridPresentation.renderFieldLabel(out, area, color, gridSize.byteSize(), name, value, shortValue);
	}
	
	private void annotateElements(FieldReader.Res<?, ?> field, Col color) throws IOException{
		for(var element : field.elements()){
			String name    = field.field().getName() + "[" + element.index() + "]";
			var    elemVal = element.value();
			
			String value  = elemVal instanceof IOInstance<?> inst? FieldReader.structName(inst) : TextUtil.toString(elemVal);
			var    detail = elemVal instanceof IOInstance<?>? new RangeMessageSpace.Detail(() -> name + ": " + FieldReader.displayString(elemVal)) : null;
			
			if(element.reference() != null){
				annotateElementReference(element.reference(), name, color);
				continue;
			}
			
			if(element.pos().size() == 0){
				messages.add(name + ": " + value, element.pos().withoutSize().toAbsoluteRanges(dataProvider, 1).iterator().next(), RangeMessageSpace.HoverEffect.NONE, color);
				continue;
			}
			
			var ranges = element.pos().toAbsoluteRanges(dataProvider).toList();
			messages.addMultiRangeOutline(name + ": " + value, detail, color.mix(Col.WHITE, 0.2F).a(1), 2, ranges);
			
			if(element.bitSize()>0){
				annotateBits(element.value(), name, color, element.bitOffset(), element.bitSize(), element.pos().withoutSize());
			}else if(element.inner() != null){
				if(element.header() != null){
					annotateElementHeader(element, name, color);
				}
				
				annotateReadRes(element.inner(), FieldReader.structFullName(element.inner().value()).hashCode());
			}else{
				drawAnnotation(ranges, color);
				var rect = gridSize.findBestRectScaled(ranges);
				if(rect != null){
					renderFieldLabel(rect, color, name, value, TextUtil.toShortString(element.value()));
				}
			}
		}
	}
	
	private void annotateElementReference(FieldInspectRead.ReferenceInfo reference, String name, Col color) throws IOException{
		var failed = !reference.value().failures().isEmpty();
		recordPointer(reference, failed? Col.RED : color.a(0.5F), name);
		if(failed) for(var failure : reference.value().failures()){
			showFailure("Reference " + name, reference.origin(), failure.error());
		}
		annotateReadRes(reference.value(), reference.type().getName().hashCode());
	}
	
	private void annotateElementHeader(FieldReader.Element element, String name, Col color) throws IOException{
		var ranges = element.header().toAbsoluteRanges(dataProvider).toList();
		
		String label = element.headerValue() != null? name + ":type" : name + ":header";
		String value = element.headerValue() != null? element.headerValue() : element.header().size() + " bytes";
		
		messages.addMultiRangeOutline(label + ": " + value, color.mix(Col.WHITE, 0.2F).a(1), 2, ranges);
		
		drawAnnotation(ranges, color);
		
		var rect = gridSize.findBestRectScaled(ranges);
		if(rect != null) renderFieldLabel(rect, color, label, value, value);
	}
	
	private <T extends IOInstance<T>> void annotateBitField(
		Object value, IOField<T, ?> field,
		Col col, int bitOffset, long bitSize, DataPos pos, FieldReader.ResSet<?> owner
	) throws IOException{
		String full = TextUtil.toString(value), shortened = TextUtil.toShortString(value);
		try{
			var typedOwner = (FieldReader.ResSet<T>)owner;
			
			full = field.instanceToString(typedOwner.ioPool(), typedOwner.value(), false).orElse(full);
			shortened = field.instanceToString(typedOwner.ioPool(), typedOwner.value(), true).orElse(shortened);
		}catch(RuntimeException ignored){ }
		
		annotateBits(value, field.toShortString(), full, shortened, col, bitOffset, bitSize, pos);
	}
	
	private void annotateBits(Object value, String name, Col col, int bitOffset, long bitSize, DataPos pos) throws IOException{
		annotateBits(value, name, TextUtil.toString(value), TextUtil.toShortString(value), col, bitOffset, bitSize, pos);
	}
	
	private void annotateBits(Object value, String name, String full, String shortened, Col col, int bitOffset, long bitSize, DataPos pos) throws IOException{
		String str;
		if(value instanceof Boolean bool){
			str = bool? "√" : "x";
		}else{
			str = shortened;
		}
		
		{
			var ranges = pos.addOffset(bitOffset/8).toAbsoluteRanges(dataProvider, BitUtils.bitsToBytes(bitOffset%8 + bitSize)).toList();
			drawByteRanges(ranges, Col.GREEN.darker(), false, false);
			
			for(Range range : ranges){
				messages.add(name + ": " + full, range, RangeMessageSpace.HoverEffect.NONE, col);
			}
		}
		
		var remaining = bitSize;
		var bitOff    = bitOffset%8;
		var movingPos = pos.addOffset(bitOffset/8);
		
		while(remaining>0){
			var trueOffset = movingPos.toAbsoluteOffset(dataProvider);
			
			int segment = (int)Math.min(remaining, Math.min(8 - bitOff, 3 - bitOff%3));
			var bitRect = DrawUtils.makeBitRect(gridSize, trueOffset, bitOff, segment);
			
			var c    = col.a(0.8F).darker();
			var mesh = newIMesh(4, 6);
			
			DrawUtilsVK.fillQuad(mesh, c, bitRect.x(), bitRect.y(), bitRect.width(), bitRect.height());
			
			out.withMinimumBytePixels(8, () -> {
				out.renderMesh(mesh);
				if(stringDrawIn(str, bitRect, col, gridSize.byteSize()*0.8F, false) instanceof Some(var draw)){
					out.renderFont(draw);
				}
			});
			
			remaining -= segment;
			bitOff += segment;
			if(bitOff == 8){
				bitOff = 0;
				movingPos = movingPos.addOffset(1);
			}
		}
	}
	private static Geometry.IndexedMesh newIMesh(int vertCapacity, int indexCapacity){
		return new Geometry.IndexedMesh(new VertexBuilder(vertCapacity), new IndexBuilder(indexCapacity));
	}
	
	private long referenceOffset(DataPos pos){
		try{
			return pos.toAbsoluteOffset(dataProvider);
		}catch(IOException|RuntimeException e){
			var  chunk = chunks.get(pos.ptr().getValue());
			long start = pos.ptr().isNull()? 0 : chunk == null? pos.ptr().getValue() : chunk.headerEnd();
			
			return Math.clamp(start + pos.offset(), 0, Math.max(0, dataSize - 1));
		}
	}
	
	private void recordPointer(FieldInspectRead.ReferenceInfo reference, Col color, String name) throws IOException{
		var   rangeO = reference.origin().toAbsoluteRanges(dataProvider).maxByD(e -> gridSize.findBestRectScaled(e).area());
		Range range;
		
		if(rangeO.isEmpty()){
			range = Range.fromSize(reference.origin().absoluteFrom(dataProvider), 0);
		}else range = rangeO.get();
		
		var target = structKey(reference.ref(), true);
		var to     = referenceOffset(target.ptr() == 0? reference.ref() : new DataPos(ChunkPointer.of(target.ptr()), target.offset()));
		var size   = Math.toIntExact(range.size());
		
		recordPointer(new Pointer(range.from(), to, size, color, name + " @ " + to, 2F, target));
	}
	
	private void recordPointer(long from, long to, int size, Col color, String message, float widthFactor){
		recordPointer(new Pointer(from, to, size, color, message, widthFactor));
	}
	
	private void recordPointer(Pointer ptr){
		pointers.add(ptr);
	}
	public void renderHover(PrimitiveBuffer target, long byteIndex, float zoom){
		var selected = renderChunkOutline(target, byteIndex, zoom, 1);
		if(selected.isEmpty()) return;
		
		var hovered = new ArrayList<Pointer>();
		for(var start : selected){
			hovered.addAll(chunkPointers.getOrDefault(start, List.of()));
		}
		
		boolean labelAll = hovered.size()<=GridPresentation.CHUNK_LABEL_LIMIT;
		var     focused  = new ArrayList<Pointer>();
		
		for(var ptr : hovered){
			if(byteIndex>=ptr.from() && byteIndex<ptr.from() + Math.max(1, ptr.size())){
				focused.add(ptr);
			}else{
				GridPresentation.renderPointer(target, gridSize, ptr, GridPresentation.Emphasis.CHUNK, zoom, 1, labelAll);
			}
		}
		
		for(var ptr : incomingPointers(byteIndex)){
			if(!focused.contains(ptr)) focused.add(ptr);
		}
		
		for(var ptr : focused){
			GridPresentation.renderPointer(target, gridSize, ptr, GridPresentation.Emphasis.FOCUS, zoom);
		}
	}
	
	List<Pointer> incomingPointers(long byteIndex){
		var result = new ArrayList<Pointer>();
		var seen   = new HashSet<StructKey>();
		
		for(var span : referencedSpans){
			if(byteIndex>=span.range().from() && byteIndex<span.range().to() && seen.add(span.key())){
				result.addAll(pointersByTarget.get(span.key()));
			}
		}
		
		return result;
	}
	
	public void renderGraphStruct(PrimitiveBuffer target, StructKey key, float zoom){
		var struct = structs.get(key);
		if(struct == null){
			renderChunkOutline(target, key.ptr(), zoom, 0.5F);
			return;
		}
		
		var color = struct.color().mix(Col.WHITE, 0.3F).a(0.9F);
		var mesh  = newIMesh(4*struct.ranges().size(), 6*struct.ranges().size());
		
		for(var range : struct.ranges()){
			DrawUtilsVK.fillByteRange(gridSize, mesh, color.a(0.15F), range);
		}
		
		target.renderMesh(mesh);
		for(var range : struct.ranges()){
			target.renderLines(GridUtils.outlineByteRange(color, gridSize, range, 2/zoom));
		}
	}
	
	private StructKey structKey(DataPos pos, boolean chunkStartIsData){
		if(!pos.ptr().isNull()){
			return new StructKey(pos.ptr().getValue(), pos.offset());
		}
		
		long abs   = pos.offset();
		var  entry = chunks.floorEntry(abs);
		
		if(entry != null){
			var chunk = entry.getValue();
			if(chunkStartIsData && abs == chunk.start()) return new StructKey(chunk.start(), 0);
			if(abs>=chunk.headerEnd() && abs<chunk.end()) return new StructKey(chunk.start(), abs - chunk.headerEnd());
		}
		
		return new StructKey(0, abs);
	}
	
	List<Pointer> pointersTo(StructKey key){
		return pointersByTarget.getOrDefault(key, List.of());
	}
	boolean hasStruct(StructKey key){
		return structs.containsKey(key);
	}
	List<Range> structRanges(StructKey key){
		var struct = structs.get(key);
		return struct == null? List.of() : struct.ranges();
	}
	
	private Set<Long> renderChunkOutline(PrimitiveBuffer target, long byteIndex, float zoom, float opacity){
		var entry = chunks.floorEntry(byteIndex);
		if(entry == null || byteIndex>=entry.getValue().end()){
			return Set.of();
		}
		
		var   selected = new HashSet<Long>();
		var   chunk    = entry.getValue();
		float alpha    = 1;
		
		while(chunk != null && selected.add(chunk.start())){
			if(alpha>=0.03F){
				var color = (chunk.free()? Col.ORANGE : Col.LIGHT_GRAY).mix(Col.WHITE, 0.4F).a(alpha*opacity);
				var range = new Range(chunk.start(), chunk.end());
				var mesh  = newIMesh(12, 18);
				
				DrawUtilsVK.fillByteRange(gridSize, mesh, color.a(alpha*0.15F), range);
				
				target.renderMesh(mesh);
				target.renderLines(GridUtils.outlineByteRange(color, gridSize, new Range(chunk.start(), chunk.headerEnd()), 2/zoom));
				target.renderLines(GridUtils.outlineByteRange(color, gridSize, range, 3/zoom));
			}
			
			chunk = chunk.next() == 0? null : chunks.get(chunk.next());
			alpha *= 0.5F;
		}
		
		return selected;
	}
	
	public void renderGraphPointer(PrimitiveBuffer target, StructKey parentKey, StructKey childKey, float zoom){
		var candidates = pointersTo(childKey);
		if(!candidates.isEmpty()){
			var parent = structs.get(parentKey);
			var chosen = candidates;
			
			if(parent != null){
				var inside = Iters.from(candidates).filter(p -> Iters.from(parent.ranges()).anyMatch(r -> p.from()>=r.from() && p.from()<r.to())).toList();
				if(!inside.isEmpty()) chosen = inside;
			}
			
			for(var ptr : chosen){
				GridPresentation.renderPointer(target, gridSize, ptr, GridPresentation.Emphasis.FOCUS, zoom, 2, true);
			}
			return;
		}
		
		renderGraphPointerByAddress(target, parentKey.ptr(), childKey.ptr(), zoom);
	}
	
	private void renderGraphPointerByAddress(PrimitiveBuffer target, long parentChunkPos, long targetPos, float zoom){
		var source = chunks.floorEntry(parentChunkPos);
		if(source == null) return;
		
		var visited = new HashSet<Long>();
		for(var ch = source.getValue(); ch != null && visited.add(ch.start()); ch = ch.next() == 0? null : chunks.get(ch.next())){
			
			for(var ptr : chunkPointers.getOrDefault(ch.start(), List.of())){
				var targetChunk = chunks.floorEntry(ptr.to());
				
				if(ptr.to() == targetPos || targetChunk != null && targetChunk.getValue().start() == targetPos){
					GridPresentation.renderPointer(target, gridSize, ptr, GridPresentation.Emphasis.FOCUS, zoom, 2, true);
				}
			}
		}
	}
	
	public List<StructCard> cardStack(long byteIndex){
		var keys = new HashSet<StructKey>();
		
		for(var span : cardSpans){
			if(byteIndex>=span.range().from() && byteIndex<span.range().to()){
				keys.add(span.key());
			}
		}
		
		return Iters.from(keys).map(cards::get).sorted(Comparator.comparingInt(StructCard::depth)).toList();
	}
	
	public String byteLocation(long byteIndex){
		var entry = chunks.floorEntry(byteIndex);
		if(entry == null || byteIndex>=entry.getValue().end()) return "@" + byteIndex;
		
		var chunk = entry.getValue();
		if(byteIndex<chunk.headerEnd()){
			return "@" + byteIndex + " — chunk " + ChunkPointer.of(chunk.start()) + " header + " + (byteIndex - chunk.start());
		}
		return "@" + byteIndex + " — " + new Reference(ChunkPointer.of(chunk.start()), byteIndex - chunk.headerEnd());
	}
	
	private void drawBytes(IterableIntPP stream, Col color, boolean withChar, boolean force) throws IOException{
		drawByteRanges(Range.fromInts(stream), color, withChar, force);
	}
	
	private void drawAnnotation(List<Range> ranges, Col color) throws IOException{
		var fill  = color.mul(0.8F);
		var fresh = Range.filterRanges(ranges, this::isNotFilled);
		var over  = Range.filterRanges(ranges, this::isFilled);
		
		drawByteRangesForced(fresh, fill.a(1), false);
		drawByteRangesForced(over, fill.a(0.6F), false);
	}
	
	private void drawByteRanges(List<Range> ranges, Col color, boolean withChar, boolean force) throws IOException{
		List<Range> actualRanges;
		if(force) actualRanges = ranges;
		else actualRanges = Range.filterRanges(ranges, this::isNotFilled);
		
		drawByteRangesForced(actualRanges, color, withChar);
	}
	
	private void drawByteRangesForced(List<Range> ranges, Col color, boolean withChar) throws IOException{
		var col        = color.mul(0.8F);
		var background = color.mul(0.6F);
		
		List<Range> clampedOverflow = Range.clamp(ranges, dataSize);
		
		fillByteRange(clampedOverflow, background);
		
		fillByteRange(
			Iters.from(ranges).filter(r -> r.to()>=dataSize).map(r -> {
				if(r.from()<dataSize) return new Range(dataSize, r.to());
				return r;
			}).toModList(),
			Col.RED.a(color.a())
		);
		
		for(var range : clampedOverflow){
			var from = Math.toIntExact(range.from());
			var to   = Math.toIntExact(range.to());
			
			var sizeI = to - from;
			var bytes = frameData.contents().read(range.from(), sizeI);
			
			out.renderBytes(range.from(), bytes, List.of(new ByteGridRender.DrawRange(from, to, col)), List.of());
		}
		
		if(withChar){
			drawChars(col, clampedOverflow);
		}
		
		for(var range : clampedOverflow){
			fill(range);
		}
	}
	
	private void drawChars(Col col, List<Range> clampedOverflow){
		var c = Col.WHITE.a(col.a()*0.6F);
		
		var fr       = out.getFontRender();
		var width    = gridSize.bytesPerRow();
		var byteSize = gridSize.byteSize();
		
		List<MsdfFontRender.StringDraw> chars = new ArrayList<>();
		
		for(Range range : clampedOverflow){
			
			try(var io = frameData.contents().ioAt(range.from())){
				for(long i = range.from(); i<range.to(); i++){
					char ub = (char)io.readUnsignedInt1();
					
					if(!fr.canDisplay(ub)){
						continue;
					}
					
					int   xi = Math.toIntExact(i%width), yi = Math.toIntExact(i/width);
					float xF = byteSize*xi, yF = byteSize*yi;
					
					if(stringDrawIn(ub + "", new GridRect(xF, yF, byteSize, byteSize), c, byteSize, false) instanceof Some(var sd)){
						chars.add(sd);
					}
				}
			}catch(IOException e){
				throw new UncheckedIOException(e);
			}
		}
		
		out.withMinimumBytePixels(8, () -> out.renderFont(chars));
	}
	
	private void fillByteRange(List<Range> ranges, Col color){
		int count = 0;
		for(Range range : ranges){
			if(!range.isEmpty()) count++;
		}
		if(count == 0) return;
		var mesh = newIMesh(1 + 4*2*count, 1 + 6*2*count);
		for(var range : ranges){
			if(range.isEmpty()) continue;
			DrawUtilsVK.fillByteRange(gridSize, mesh, color, range);
		}
		out.renderMesh(mesh);
	}
	
	private Match<MsdfFontRender.StringDraw> stringDrawIn(MsdfFontRender.StringDraw draw, GridRect area, boolean alignLeft){
		return stringDrawIn(draw.string(), area, draw.color(), draw.pixelHeight(), alignLeft);
	}
	private Match<MsdfFontRender.StringDraw> stringDrawIn(String s, GridRect area, Col color, float fontScale, boolean alignLeft){
		return GridUtils.stringDrawIn(out.getFontRender(), s, area, color, fontScale, alignLeft);
	}
	private void outlineByteRange(GridUtils.ByteGridSize gridSize, Col color, Range range, float lineWidth){
		var lines = GridUtils.outlineByteRange(color, gridSize, range, lineWidth);
		out.renderLines(lines);
	}
	
	private boolean isNotFilled(long idx){ return !filled.get(Math.toIntExact(idx)); }
	private boolean isFilled(long idx)   { return filled.get(Math.toIntExact(idx)); }
	private void fill(long idx)          { filled.set(Math.toIntExact(idx)); }
	private void fill(Range range)       { fill(range.from(), range.to()); }
	private void fill(long start, long end){
		for(long i = start; i<end; i++){
			filled.set(Math.toIntExact(i));
		}
	}
	
}
