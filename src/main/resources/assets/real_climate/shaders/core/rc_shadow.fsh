#version 150

in vec3 vView;

uniform sampler2D HeightMap;   // RGBA8: R,G - верхняя граница препятствия (16 бит), B - толщина, A - непрозрачность
uniform mat4 InvViewMat;
uniform vec4 uCamMod;   // x,z - позиция камеры по модулю 512, y - высота, w - радиус действия
uniform vec4 uCamAbs;   // абсолютная позиция камеры (для облаков)
uniform vec4 uLight;    // xyz - направление на солнце/луну, w - её сила 0..1 (0 - нет небесного света)
uniform vec4 uShadow;   // x - макс. тёмность тени, y - макс. длина луча, z - число шагов, w - число сущностей
uniform vec4 uCloud;    // x - покрытие облаков, y - плотность
uniform vec4 uCloud2;   // x - число точечных источников света, w - время
uniform vec4 uWind;     // xy - смещение облаков
uniform vec4 uLayer;    // x - основание облаков, y - толщина, w - коэффициент ослабления
uniform float uBoxes[144];  // до 24 сущностей: min.xyz, max.xyz относительно камеры
uniform float uLights[16];  // до 4 точечных источников: xyz относительно камеры, w - яркость 0..1

out vec4 fragColor;

float hash13(vec3 p3) {
    p3 = fract(p3 * 0.1031);
    p3 += dot(p3, p3.zyx + 31.32);
    return fract((p3.x + p3.y) * p3.z);
}

float vnoise(vec3 x) {
    vec3 i = floor(x);
    vec3 f = fract(x);
    f = f * f * (3.0 - 2.0 * f);
    float n000 = hash13(i);
    float n100 = hash13(i + vec3(1.0, 0.0, 0.0));
    float n010 = hash13(i + vec3(0.0, 1.0, 0.0));
    float n110 = hash13(i + vec3(1.0, 1.0, 0.0));
    float n001 = hash13(i + vec3(0.0, 0.0, 1.0));
    float n101 = hash13(i + vec3(1.0, 0.0, 1.0));
    float n011 = hash13(i + vec3(0.0, 1.0, 1.0));
    float n111 = hash13(i + vec3(1.0, 1.0, 1.0));
    return mix(mix(mix(n000, n100, f.x), mix(n010, n110, f.x), f.y),
               mix(mix(n001, n101, f.x), mix(n011, n111, f.x), f.y), f.z);
}

float fbm(vec3 p, int oct) {
    float a = 0.5;
    float s = 0.0;
    for (int i = 0; i < 4; i++) {
        if (i >= oct) {
            break;
        }
        s += a * vnoise(p);
        p = p * 2.03 + vec3(1.7, 9.2, 3.4);
        a *= 0.5;
    }
    return s;
}

// Та же плотность облаков, что и в rc_clouds.fsh: тень на земле ляжет ровно под видимыми облаками.
float cloudDensity(vec3 p) {
    vec3 q = p;
    q.xz -= uWind.xy;
    float b = fbm(vec3(q.x * 0.0040, 5.3, q.z * 0.0040), 3);
    float th = mix(0.70, 0.46, uCloud.x);
    float m = clamp((b - th) / 0.20, 0.0, 1.0);
    if (m <= 0.0) {
        return 0.0;
    }
    float hh = (p.y - uLayer.x) / uLayer.y;
    float n3 = vnoise(q * vec3(0.022, 0.034, 0.022) + vec3(0.0, uCloud2.w * 0.004, 0.0));
    float top = (m * m * (3.0 - 2.0 * m)) * (0.50 + 0.65 * n3);
    float d = clamp((top - hh) * 3.2, 0.0, 1.0) * smoothstep(0.0, 0.30, hh);
    if (d <= 0.0) {
        return 0.0;
    }
    float er = vnoise(q * vec3(0.075, 0.100, 0.075) + vec3(7.1, 0.0, 2.3));
    d = clamp(d * (0.55 + 0.90 * er) - 0.10, 0.0, 1.0);
    return d * uCloud.y;
}

vec4 hfetch(vec2 xz) {
    return texture(HeightMap, (mod(floor(xz), 512.0) + 0.5) / 512.0);
}

// Верхняя граница и низ препятствия в колонке
vec2 columnTopBot(vec4 s) {
    float top = (floor(s.r * 255.0 + 0.5) * 256.0 + floor(s.g * 255.0 + 0.5)) / 64.0 - 128.0;
    float thick = s.b > 0.995 ? 1000.0 : floor(s.b * 255.0 + 0.5);
    return vec2(top, top - thick);
}

// Луч от ro по направлению rd проходит через коробку [bmin, bmax] раньше, чем через tmax?
float rayBox(vec3 ro, vec3 rd, vec3 bmin, vec3 bmax, float tmax) {
    vec3 inv = vec3(1.0) / rd;
    vec3 t0 = (bmin - ro) * inv;
    vec3 t1 = (bmax - ro) * inv;
    vec3 tmn = min(t0, t1);
    vec3 tmx = max(t0, t1);
    float tn = max(max(tmn.x, tmn.y), tmn.z);
    float tf = min(min(tmx.x, tmx.y), tmx.z);
    float tn0 = max(tn, 0.0);
    return (tf > tn0 && tn0 < tmax) ? 1.0 : 0.0;
}

vec3 safeDir(vec3 d) {
    if (abs(d.x) < 1.0e-4) {
        d.x = 1.0e-4;
    }
    if (abs(d.y) < 1.0e-4) {
        d.y = 1.0e-4;
    }
    if (abs(d.z) < 1.0e-4) {
        d.z = 1.0e-4;
    }
    return d;
}

void main() {
    vec3 rel = (InvViewMat * vec4(vView, 0.0)).xyz;
    float dist = length(rel);
    float fade = 1.0 - smoothstep(uCamMod.w * 0.65, uCamMod.w, dist);
    int nl = int(uCloud2.x + 0.5);
    bool sunOn = uLight.w > 0.001;
    if (fade <= 0.001 || (!sunOn && nl == 0)) {
        discard;
    }
    vec3 L = normalize(uLight.xyz);
    vec3 p = vec3(uCamMod.x + rel.x, uCamMod.y + rel.y, uCamMod.z + rel.z);
    int nb = int(uShadow.w);
    vec3 roBox = rel + vec3(0.0, 0.06, 0.0);

    float shadow = 0.0;
    float cloudSh = 0.0;

    if (sunOn) {
        // Размытие краёв: направление луча слегка смещается в пределах «диска солнца», смещение своё у каждого пикселя.
        float ign = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
        float ign2 = fract(ign * 7.3137 + 0.3719);
        vec3 up = abs(L.y) < 0.99 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
        vec3 T = normalize(cross(up, L));
        vec3 B = cross(L, T);
        float ang = ign * 6.2831853;
        float rad = sqrt(ign2) * 0.050;
        vec3 Lj = normalize(L + (T * cos(ang) + B * sin(ang)) * rad);

        // рельеф, деревья, постройки
        float t = 0.7;
        int steps = int(uShadow.z);
        for (int i = 0; i < 48; i++) {
            if (i >= steps || t > uShadow.y || shadow > 0.97) {
                break;
            }
            vec3 q = p + Lj * t;
            q.y += 0.10;
            vec4 s = hfetch(q.xz);
            if (s.a > 0.0) {
                vec2 tb = columnTopBot(s);
                float d = tb.x - q.y;
                float inside = smoothstep(-(0.10 + 0.03 * t), 0.45 + 0.14 * t, d);
                float aboveBottom = smoothstep(tb.y - 0.15, tb.y + 0.45, q.y);
                shadow = max(shadow, s.a * inside * aboveBottom);
            }
            t = t * 1.06 + 0.5;
        }

        // сущности (мобы, игрок, транспорт из любых модов)
        if (nb > 0 && shadow < 0.97) {
            vec3 rd = safeDir(Lj);
            float es = 0.0;
            for (int i = 0; i < 24; i++) {
                if (i >= nb) {
                    break;
                }
                int o = i * 6;
                vec3 bmin = vec3(uBoxes[o], uBoxes[o + 1], uBoxes[o + 2]);
                vec3 bmax = vec3(uBoxes[o + 3], uBoxes[o + 4], uBoxes[o + 5]);
                float core = rayBox(roBox, rd, bmin, bmax, 1000.0);
                float soft = rayBox(roBox, rd, bmin - vec3(0.30), bmax + vec3(0.30), 1000.0);
                es = max(es, max(core * 0.85, soft * 0.45));
            }
            shadow = max(shadow, es);
        }

        // тень облаков
        if (uCloud.x > 0.02 && L.y > 0.04) {
            vec3 pa = uCamAbs.xyz + rel;
            float c0 = (uLayer.x - pa.y) / L.y;
            float c1 = (uLayer.x + uLayer.y - pa.y) / L.y;
            if (c1 > 0.0) {
                c0 = max(c0, 0.0);
                float seg = (c1 - c0) / 3.0;
                float od = 0.0;
                for (int k = 0; k < 3; k++) {
                    vec3 pc = pa + L * (c0 + (float(k) + 0.5) * seg);
                    od += cloudDensity(pc) * seg;
                }
                cloudSh = 1.0 - exp(-od * uLayer.w * 1.1);
            }
        }
    }

    // ---------- точечные источники света (факелы, лава, лампы): луч к источнику через рельеф и сущностей ----------
    float torchSh = 0.0;
    if (nl > 0) {
        float tsum = 0.0;
        float tocc = 0.0;
        int nbt = min(nb, 8);
        for (int i = 0; i < 4; i++) {
            if (i >= nl) {
                break;
            }
            vec3 lp = vec3(uLights[i * 4], uLights[i * 4 + 1], uLights[i * 4 + 2]);
            float em = uLights[i * 4 + 3];
            vec3 d = lp - rel;
            float dl = length(d);
            float range = 5.0 + 11.0 * em;
            if (dl > range || dl < 0.8) {
                continue;
            }
            float att = pow(1.0 - dl / range, 1.5) * em;
            vec3 dn = d / dl;
            float occ = 0.0;
            float tt = 0.7;
            for (int k = 0; k < 10; k++) {
                if (tt > dl - 0.7 || occ > 0.97) {
                    break;
                }
                vec3 q = p + dn * tt;
                q.y += 0.25;
                vec4 s = hfetch(q.xz);
                if (s.a > 0.0) {
                    vec2 tb = columnTopBot(s);
                    float ins = smoothstep(-0.05, 0.40, tb.x - q.y) * smoothstep(tb.y - 0.15, tb.y + 0.40, q.y);
                    occ = max(occ, s.a * ins);
                }
                tt = tt * 1.18 + 0.45;
            }
            if (nbt > 0 && occ < 0.97) {
                vec3 rd = safeDir(dn);
                for (int b = 0; b < 8; b++) {
                    if (b >= nbt) {
                        break;
                    }
                    int o = b * 6;
                    vec3 bmin = vec3(uBoxes[o], uBoxes[o + 1], uBoxes[o + 2]);
                    vec3 bmax = vec3(uBoxes[o + 3], uBoxes[o + 4], uBoxes[o + 5]);
                    occ = max(occ, rayBox(roBox, rd, bmin, bmax, dl - 0.5) * 0.85);
                }
            }
            tsum += att;
            tocc += att * occ;
        }
        if (tsum > 0.001) {
            torchSh = (tocc / tsum) * clamp(tsum * 1.6, 0.0, 1.0);
        }
    }

    float aSun = sunOn ? max(shadow, cloudSh * 0.85) * uShadow.x * uLight.w : 0.0;
    float aTorch = torchSh * 0.62 * (1.0 - clamp(uLight.w * 1.4, 0.0, 0.85));
    float a = max(aSun, aTorch) * fade;
    if (a < 0.004) {
        discard;
    }
    fragColor = vec4(0.03, 0.04, 0.09, a);
}
