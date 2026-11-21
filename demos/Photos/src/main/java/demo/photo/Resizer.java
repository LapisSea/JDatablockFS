package demo.photo;

import org.joml.Vector2fc;
import org.joml.Vector2ic;

interface Resizer{
	Vector2ic resize(Vector2fc value, Vector2ic size);
}
