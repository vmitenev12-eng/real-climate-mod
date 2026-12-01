#version 150

in vec3 Position;

uniform mat4 ProjMat;

out vec3 vView;

void main() {
    // Вершины купола уже в координатах вида (их преобразует процессор), поэтому ModelViewMat не нужна.
    vView = Position;
    gl_Position = ProjMat * vec4(Position, 1.0);
}
