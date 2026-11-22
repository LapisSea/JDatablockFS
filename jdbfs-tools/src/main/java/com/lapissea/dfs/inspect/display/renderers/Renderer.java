package com.lapissea.dfs.inspect.display.renderers;

import com.lapissea.dfs.inspect.display.DeviceGC;
import com.lapissea.dfs.inspect.display.VulkanCodeException;
import com.lapissea.dfs.inspect.display.vk.BackedVkBuffer;
import com.lapissea.dfs.inspect.display.vk.MappedVkMemory;
import com.lapissea.dfs.inspect.display.vk.VulkanResource;
import com.lapissea.dfs.inspect.display.vk.enums.VkBufferUsageFlag;
import com.lapissea.dfs.inspect.display.vk.wrap.Device;

public interface Renderer<RB extends Renderer.ResourceBuffer, RT extends Renderer.RenderToken> extends VulkanResource{
	
	
	final class IndexedMeshBuffer implements ResourceBuffer{
		
		private BackedVkBuffer vbos;
		private BackedVkBuffer ibos;
		private long           vboPos;
		private long           iboPos;
		
		@Override
		public void destroy() throws VulkanCodeException{
			if(vbos == null) return;
			vbos.destroy();
			vbos = null;
			ibos.destroy();
			ibos = null;
		}
		
		public BackedVkBuffer vbos(){ return vbos; }
		public BackedVkBuffer ibos(){ return ibos; }
		
		@Override
		public void reset(){
			vboPos = iboPos = 0;
		}
		
		public record VBIBMem(MappedVkMemory vboMem, MappedVkMemory iboMem) implements AutoCloseable{
			@Override
			public void close() throws VulkanCodeException{
				vboMem.close();
				iboMem.close();
			}
		}
		
		/**
		 * @param iboAlignment byte size of the index type. Meshes with different index types share the buffer, and an index
		 *                     buffer bound at an offset that is not a multiple of its index size is undefined behavior:
		 *                     drivers read indices shifted by a few bytes, which draws triangles across unrelated meshes.
		 */
		public VBIBMem requestMemory(DeviceGC deviceGC, Device device, long vboMemory, long iboMemory, int iboAlignment) throws VulkanCodeException{
			iboPos = Math.ceilDiv(iboPos, iboAlignment)*iboAlignment;
			
			var oldVboSize = vbos == null? 0 : vbos.size();
			var oldIboSize = ibos == null? 0 : ibos.size();
			
			var newVboSize = vboPos + vboMemory;
			var newIboSize = iboPos + iboMemory;
			
			// Grown by half again, every mesh of a scene is appended here and exact growth copied it all each time.
			if(vbos == null || newVboSize>oldVboSize){
				var newBuff = device.allocateHostBuffer(Math.max(newVboSize, oldVboSize*3/2), VkBufferUsageFlag.VERTEX_BUFFER);
				if(vbos != null){
					vbos.transferTo(newBuff, vboPos);
					deviceGC.destroyLater(vbos);
				}
				vbos = newBuff;
			}
			if(ibos == null || newIboSize>oldIboSize){
				var newBuff = device.allocateHostBuffer(Math.max(newIboSize, oldIboSize*3/2), VkBufferUsageFlag.INDEX_BUFFER);
				if(ibos != null){
					ibos.transferTo(newBuff, iboPos);
					deviceGC.destroyLater(ibos);
				}
				ibos = newBuff;
			}
			
			var vboMem = vbos.update(vboPos, vboMemory);
			var iboMem = ibos.update(iboPos, iboMemory);
			vboPos += vboMemory;
			iboPos += iboMemory;
			return new VBIBMem(vboMem, iboMem);
		}
		
	}
	
	interface ResourceBuffer extends VulkanResource{
		void reset();
	}
	
	interface RenderToken{ }
	
}
