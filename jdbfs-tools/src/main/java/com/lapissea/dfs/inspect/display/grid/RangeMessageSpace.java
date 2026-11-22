package com.lapissea.dfs.inspect.display.grid;

import com.lapissea.dfs.inspect.display.Col;
import com.lapissea.dfs.tools.DrawUtils;
import com.lapissea.dfs.tools.DrawUtils.Range;
import com.lapissea.iterableplus.Iters;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

public class RangeMessageSpace{
	
	public sealed interface HoverEffect{
		record None() implements HoverEffect{ }
		
		None NONE = new None();
		
		record Outline(Col color, float lineWidth) implements HoverEffect{ }
		
		record MultiOutline(Col color, float lineWidth, List<Range> ranges) implements HoverEffect{ }
		
	}
	
	private record Node(Range range, ArrayList<Node> children, Message val) implements Comparable<Node>{
		private Node(Message val)             { this(val.range, new ArrayList<>(), val); }
		private Node(Range range, Message val){ this(range, new ArrayList<>(), val); }
		
		@Override
		public int compareTo(Node o){ return Long.compare(range.from(), o.range().from()); }
		
		private void all(List<Message> dst){
			if(val != null) dst.add(val);
			for(Node child : children){
				child.all(dst);
			}
		}
		
		private void relax(){
			if(children.size()>=6){
				doRelax();
			}
		}
		
		private void doRelax(){
			var ch = new ArrayList<Message>();
			for(Node child : children){
				child.all(ch);
			}
			Collections.sort(ch);
			
			var split = ch.size()/2;
			var l1    = ch.subList(0, split);
			var l2    = ch.subList(split, ch.size());
			
			children.clear();
			children.add(new Node(calcRange(l1), Iters.from(l1).map(Node::new).asCollection(ArrayList::new), null));
			children.add(new Node(calcRange(l2), Iters.from(l2).map(Node::new).asCollection(ArrayList::new), null));
			children.trimToSize();
		}
		
		private Range calcRange(List<Message> l1){
			return new Range(
				Iters.from(l1).map(Message::range).mapToLong(Range::from).min(0),
				Iters.from(l1).map(Message::range).mapToLong(Range::to).max(0)
			);
		}
		
		public int collect(long p, List<Message> result){
			if(range.from()>p || range.to()<=p) return 1;
			if(val != null){
				result.add(val);
			}
			
			relax();
			
			var count = 1;
			for(var child : children){
				count += child.collect(p, result);
			}
			return count;
		}

//		private String toTreeString(){
//			return toTreeString(0);
//		}
//		private String toTreeString(int indent){
//			StringBuilder sb = new StringBuilder();
//			sb.append("  ".repeat(indent))
//			  .append(val == null? "" : val.message)
//			  .append(" [")
//			  .append(range)
//			  .append("]")
//			  .append('\n');
//			for(var child : children){
//				sb.append(child.toTreeString(indent + 1));
//			}
//			return sb.toString();
//		}
	}
	
	public static final class Detail{
		private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("message-detail").factory());
		
		private Supplier<String> source;
		private String           text;
		private boolean          requested;
		
		public Detail(Supplier<String> source){ this.source = Objects.requireNonNull(source); }
		
		public String get(){
			Supplier<String> src;
			synchronized(this){
				if(source == null || requested) return text;
				requested = true;
				src = source;
			}
			
			WORKER.execute(() -> {
				String made;
				try{
					made = src.get();
				}catch(RuntimeException|AssertionError|StackOverflowError e){
					made = null;
				}
				synchronized(this){
					text = made;
					source = null;
				}
			});
			return null;
		}
	}
	
	public record Message(String message, Detail detail, Range range, HoverEffect hoverEffect, long id, Col textColor) implements Comparable<Message>{
		public Message{
			Objects.requireNonNull(message);
			Objects.requireNonNull(range);
			Objects.requireNonNull(hoverEffect);
		}
		public Message(String message, Range range, HoverEffect hoverEffect, long id){
			this(message, null, range, hoverEffect, id, null);
		}
		
		public String text(){
			var text = detail == null? null : detail.get();
			return text == null? message : text;
		}
		
		public Col color(){
			if(textColor != null) return textColor;
			return switch(hoverEffect){
				case HoverEffect.None ignored -> null;
				case HoverEffect.Outline o -> o.color();
				case HoverEffect.MultiOutline o -> o.color();
			};
		}
		@Override
		public int compareTo(Message o){
			return Long.compare(range.from(), o.range().from());
		}
	}
	
	private long idCounter;
	
	private final Node root = new Node(new Range(Long.MIN_VALUE, Long.MAX_VALUE), null);
	
	public void addMultiRangeOutline(String message, Col color, float lineWidth, List<Range> ranges){
		addMultiRangeOutline(message, null, color, lineWidth, ranges);
	}
	public void addMultiRangeOutline(String message, Detail detail, Col color, float lineWidth, List<Range> ranges){
		for(DrawUtils.Range rng : ranges){
			addOutline(message, detail, rng, color, lineWidth, ranges);
		}
	}
	
	public void addOutline(String message, Range range, Col color, float lineWidth){
		add(message, range, new HoverEffect.Outline(color, lineWidth));
	}
	public void addOutline(String message, Range range, Col color, float lineWidth, List<Range> ranges){
		addOutline(message, null, range, color, lineWidth, ranges);
	}
	private void addOutline(String message, Detail detail, Range range, Col color, float lineWidth, List<Range> ranges){
		if(ranges.isEmpty()) return;
		if(ranges.size() == 1 && ranges.getFirst().equals(range)){
			add(message, detail, range, new HoverEffect.Outline(color, lineWidth), null);
		}else{
			add(message, detail, range, new HoverEffect.MultiOutline(color, lineWidth, ranges), null);
		}
	}
	
	public void add(String message, Range range){
		add(message, range, HoverEffect.NONE);
	}
	public void add(String message, Range range, HoverEffect hoverEffect){
		add(message, range, hoverEffect, null);
	}
	public void add(String message, Range range, HoverEffect hoverEffect, Col textColor){
		add(message, null, range, hoverEffect, textColor);
	}
	private void add(String message, Detail detail, Range range, HoverEffect hoverEffect, Col textColor){
		var msg = new Message(message, detail, range, hoverEffect, idCounter++, textColor);
		root.children.add(new Node(range, msg));
	}
	
	public List<Message> collect(long hoverIndex){
		var result = new ArrayList<Message>();
		var c      = root.collect(hoverIndex, result);
		result.sort(Comparator.comparingLong(Message::id).reversed());
//		LogUtil.println(root.toTreeString());
//		LogUtil.println(c);
		return result;
	}
}
