#version 150

in vec3 Position;

uniform mat4 ProjMat;

out vec3 vView;

void main() {
    // Вершины уже в координатах вида (преобразованы на процессоре), мировая позиция восстанавливается в фрагментном шейдере.
    vView = Position;
    gl_Position = ProjMat * vec4(Position, 1.0);
}
