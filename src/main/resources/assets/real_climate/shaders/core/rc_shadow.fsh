#version 150

in vec3 vView;

uniform sampler2D HeightMap;   // RGBA8: R,G - верхняя граница препятствия (16 бит), B - толщина, A - непрозрачность
uniform sampler2D VoxelMap;    // локальная сетка 48x32x48: тексел (x + 48*z, y), R - непрозрачность
uniform sampler2D DepthMap;    // буфер глубины кадра (режим «по буферу глубины»)
uniform mat4 InvViewMat;
uniform mat4 InvProjMat;
uniform vec4 uScreen;   // x > 0.5 - режим по буферу глубины, yz - размер экрана
uniform vec4 uVoxOrg;   // xyz - начало сетки относительно камеры, w > 0.5 - сетка готова
uniform vec4 uCamMod;   // x,z - позиция камеры по модулю 512, y - высота, w - радиус действия
uniform vec4 uCamAbs;   // абсолютная позиция камеры (для облаков)
uniform vec4 uLight;    // xyz - направление на солнце/луну, w - её сила 0..1 (0 - нет небесного света)
uniform vec4 uShadow;   // x - макс. тёмность тени, y - макс. длина луча, z - число шагов, w - число сущностей
uniform vec4 uCloud;    // x - покрытие облаков (0..1, до 2 - сплошная облачность), y - плотность
uniform vec4 uCloud2;   // x - число точечных источников света, w - время
uniform vec4 uWind;     // xy - смещение облаков
uniform vec4 uLayer;    // x - основание облаков, y - толщина, z - сила тени от неба (0 глубоко под землёй), w - ослабление облаков
uniform float uBoxes[144];  // до 24 сущностей: min.xyz, max.xyz относительно камеры
uniform float uLights[16];  // до 4 точечных источников: xyz относительно камеры, w - яркость 0..1

out vec4 fragColor;

const vec3 VDIM = vec3(48.0, 32.0, 48.0);
const vec2 VATLAS = vec2(2304.0, 32.0);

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
    float th = uCloud.x <= 1.0 ? mix(0.70, 0.46, uCloud.x) : mix(0.46, 0.06, min(uCloud.x - 1.0, 1.0));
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

// ---------- трёхмерная сетка вокселей ----------

bool inVox(vec3 g) {
    return uVoxOrg.w > 0.5 && g.x > 0.0 && g.y > 0.0 && g.z > 0.0 && g.x < VDIM.x && g.y < VDIM.y && g.z < VDIM.z;
}

float voxFetch(ivec3 c) {
    vec2 uv = (vec2(float(c.x + 48 * c.z), float(c.y)) + 0.5) / VATLAS;
    return texture(VoxelMap, uv).r;
}

// Расстояние до выхода луча из сетки (g - точка в координатах сетки)
float voxExit(vec3 g, vec3 rd) {
    vec3 tb = mix((vec3(0.0) - g) / rd, (VDIM - g) / rd, step(0.0, rd));
    return max(0.0, min(tb.x, min(tb.y, tb.z)));
}

// Честный луч по блокам (DDA): накапливаем поглощение проходимых блоков (листва, стекло, плиты)
float traceVox(vec3 ro, vec3 rd, float tmax) {
    vec3 g = ro - uVoxOrg.xyz;
    vec3 inv = vec3(1.0) / rd;
    ivec3 c = ivec3(floor(g));
    ivec3 stp = ivec3(sign(rd));
    vec3 tDelta = abs(inv);
    vec3 tMx = (vec3(c) + step(0.0, rd) - g) * inv;
    float trans = 1.0;
    for (int i = 0; i < 64; i++) {
        if (c.x < 0 || c.y < 0 || c.z < 0 || c.x >= 48 || c.y >= 32 || c.z >= 48) {
            break;
        }
        float tn = min(tMx.x, min(tMx.y, tMx.z));
        if (i > 0) {
            trans *= 1.0 - voxFetch(c);
        }
        if (trans < 0.03 || tn > tmax) {
            break;
        }
        if (tMx.x <= tn) {
            c.x += stp.x;
            tMx.x += tDelta.x;
        } else if (tMx.y <= tn) {
            c.y += stp.y;
            tMx.y += tDelta.y;
        } else {
            c.z += stp.z;
            tMx.z += tDelta.z;
        }
    }
    return 1.0 - trans;
}

void main() {
    // ---------- позиция точки относительно камеры и нормаль ----------
    bool scr = uScreen.x > 0.5;
    vec3 rel;
    vec3 nrm = vec3(0.0, 1.0, 0.0);
    float dp = 0.0;
    if (scr) {
        vec2 uv = gl_FragCoord.xy / uScreen.yz;
        dp = texture(DepthMap, uv).r;
        vec4 ndc = vec4(uv * 2.0 - 1.0, dp * 2.0 - 1.0, 1.0);
        vec4 vp = InvProjMat * ndc;
        vp /= vp.w;
        rel = (InvViewMat * vec4(vp.xyz, 0.0)).xyz;
        vec3 n = cross(dFdx(rel), dFdy(rel));
        if (dot(n, n) > 1.0e-12) {
            n = normalize(n);
            if (dot(n, rel) > 0.0) {
                n = -n;
            }
            nrm = n;
        }
        if (dp >= 0.99999) {
            discard;
        }
    } else {
        rel = (InvViewMat * vec4(vView, 0.0)).xyz;
    }

    float dist = length(rel);
    float fade = 1.0 - smoothstep(uCamMod.w * 0.65, uCamMod.w, dist);
    int nl = int(uCloud2.x + 0.5);
    bool sunOn = uLight.w > 0.001;
    if (fade <= 0.001 || (!sunOn && nl == 0)) {
        discard;
    }
    vec3 L = normalize(uLight.xyz);
    vec3 p = vec3(uCamMod.x + rel.x, uCamMod.y + rel.y, uCamMod.z + rel.z) + nrm * 0.04;
    vec3 start = rel + nrm * 0.08 + vec3(0.0, 0.06, 0.0);   // начало лучей (относительно камеры)
    vec3 gStart = start - uVoxOrg.xyz;
    bool recvIn = inVox(gStart);
    int nb = int(uShadow.w);
    vec3 roBox = rel + vec3(0.0, 0.06, 0.0);
    float ignP = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));

    float shadow = 0.0;
    float cloudSh = 0.0;

    if (sunOn) {
        float ign = ignP;
        float ign2 = fract(ign * 7.3137 + 0.3719);
        vec3 up = abs(L.y) < 0.99 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
        vec3 T = normalize(cross(up, L));
        vec3 B = cross(L, T);
        float ang = ign * 6.2831853;
        float rad = sqrt(ign2) * 0.050;
        vec3 Lj = normalize(L + (T * cos(ang) + B * sin(ang)) * rad);
        vec3 rdj = safeDir(Lj);

        if (scr) {
            shadow = max(shadow, smoothstep(0.08, -0.10, dot(nrm, L)) * 0.8);
        }

        float t = 0.7;
        vec4 s0 = hfetch(p.xz);
        bool covered = false;
        if (s0.a > 0.0) {
            vec2 tb0 = columnTopBot(s0);
            covered = tb0.x > p.y + 2.5 && tb0.y < p.y;
        }
        if (covered && recvIn) {
            float te = voxExit(gStart, rdj);
            shadow = max(shadow, traceVox(start, rdj, te));
            t = te + 0.4;
        }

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

        if (nb > 0 && shadow < 0.97) {
            float es = 0.0;
            for (int i = 0; i < 24; i++) {
                if (i >= nb) {
                    break;
                }
                int o = i * 6;
                vec3 bmin = vec3(uBoxes[o], uBoxes[o + 1], uBoxes[o + 2]);
                vec3 bmax = vec3(uBoxes[o + 3], uBoxes[o + 4], uBoxes[o + 5]);
                float core = rayBox(roBox, rdj, bmin, bmax, 1000.0);
                float soft = rayBox(roBox, rdj, bmin - vec3(0.30), bmax + vec3(0.30), 1000.0);
                es = max(es, max(core * 0.85, soft * 0.45));
            }
            shadow = max(shadow, es);
        }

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

    // ---------- точечные источники света: мягкая тень (светило - шар радиусом ~0.4 блока, по два луча на пиксель) ----------
    float tsum = 0.0;
    float tocc = 0.0;
    float torchSh = 0.0;
    if (nl > 0) {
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
            if (recvIn && inVox(lp - uVoxOrg.xyz)) {
                float n1 = fract(ignP + 0.38196601 * float(i));
                float n2 = fract(n1 * 7.3137 + 0.3719);
                float n3 = fract(n2 * 5.1731 + 0.6180);
                float a1 = n1 * 6.2831853;
                vec3 j1 = vec3(cos(a1) * sqrt(n2), n3 - 0.5, sin(a1) * sqrt(n2)) * 0.42;
                float n4 = fract(n1 + 0.5);
                float n5 = fract(n4 * 7.3137 + 0.3719);
                float n6 = fract(n5 * 5.1731 + 0.6180);
                float a2 = n4 * 6.2831853;
                vec3 j2 = vec3(cos(a2) * sqrt(n5), n6 - 0.5, sin(a2) * sqrt(n5)) * 0.42;
                vec3 d1 = lp + j1 - start;
                vec3 d2 = lp + j2 - start;
                float l1 = length(d1);
                float l2 = length(d2);
                float o1 = traceVox(start, safeDir(d1 / max(l1, 0.01)), l1 - 0.6);
                float o2 = traceVox(start, safeDir(d2 / max(l2, 0.01)), l2 - 0.6);
                occ = 0.5 * (o1 + o2);
            }
            if (scr) {
                occ = max(occ, smoothstep(0.08, -0.10, dot(nrm, dn)) * 0.6);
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
                    occ = max(occ, rayBox(roBox, rd, bmin - vec3(0.12), bmax + vec3(0.12), dl - 0.5) * 0.85);
                }
            }
            tsum += att;
            tocc += att * occ;
        }
        if (tsum > 0.001) {
            torchSh = (tocc / tsum) * clamp(tsum * 1.6, 0.0, 1.0);
        }
    }

    float tlit = clamp((tsum - tocc) * 1.4, 0.0, 1.0);
    float aSun = sunOn ? min(max(shadow, cloudSh * 0.85) * uShadow.x * 1.2, 0.85) * uLight.w * uLayer.z : 0.0;
    aSun *= (1.0 - 0.85 * tlit);
    // внутри помещений (uLayer.z мало) дневной свет не гасит тени от факелов
    float aTorch = torchSh * 0.95 * (1.0 - clamp(uLight.w * 1.1, 0.0, 0.8) * uLayer.z);
    float a = max(aSun, aTorch) * fade;
    if (a < 0.004) {
        discard;
    }
    fragColor = vec4(0.03, 0.04, 0.09, a);
}
