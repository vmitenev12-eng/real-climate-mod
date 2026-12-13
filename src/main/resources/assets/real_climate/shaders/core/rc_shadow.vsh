#version 150

in vec3 Position;

uniform mat4 ProjMat;
uniform vec4 uScreen;   // x > 0.5 - режим по буферу глубины: чёртим полный экран, Position - уже координаты экрана

out vec3 vView;

void main() {
    vView = Position;
    if (uScreen.x > 0.5) {
        gl_Position = vec4(Position.xy, 0.0, 1.0);
    } else {
        // Вершины уже в координатах вида (преобразованы на процессоре), мировая позиция восстанавливается в фрагментном шейдере.
        gl_Position = ProjMat * vec4(Position, 1.0);
    }
}
