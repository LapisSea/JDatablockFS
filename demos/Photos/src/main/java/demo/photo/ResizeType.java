package demo.photo;

import org.joml.Vector2fc;
import org.joml.Vector2i;
import org.joml.Vector2ic;

public enum ResizeType implements Resizer{
	
	NONE("#", 0, (value, size) -> size),
	PIXELS("#px", 256, (value, size) -> new Vector2i(size).min(new Vector2i((int)value.x(), (int)value.y()))),
	PERCENT("#%", .05, (value, size) -> new Vector2i((int)(value.x()*size.x()), (int)(value.y()*size.y()))),
	;
	
	private final Resizer resizer;
	public final  String  format;
	public final  double  stepSize;
	
	ResizeType(String format, double stepSize, Resizer resizer){
		this.format = format;
		this.stepSize = stepSize;
		this.resizer = resizer;
	}
	
	@Override
	public Vector2ic resize(Vector2fc value, Vector2ic size){
		return resizer.resize(value, size);
	}
}
