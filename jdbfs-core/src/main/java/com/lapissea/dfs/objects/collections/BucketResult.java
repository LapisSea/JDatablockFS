package com.lapissea.dfs.objects.collections;

import java.util.Objects;

sealed interface BucketResult<T>{
	record EmptyIndex<T>(long index) implements BucketResult<T>{
		public EmptyIndex{
			if(index<0) throw new IllegalArgumentException("index should not be negative");
		}
	}
	
	record TailNode<T>(IONode<T> node) implements BucketResult<T>{
		public TailNode{ Objects.requireNonNull(node); }
	}
	
	/**
	 * @param storedKey key from the node, null if it is not needed
	 * @param decoded   full value of the node, null if it is not needed
	 */
	record EqualsResult<T>(
		long index, IONode<T> previous, IONode<T> node, Object storedKey, T decoded
	) implements BucketResult<T>{
		public EqualsResult{ Objects.requireNonNull(node); }
		EqualsResult(long index, IONode<T> previous, IONode<T> node){
			this(index, previous, node, null, null);
		}
	}
}
