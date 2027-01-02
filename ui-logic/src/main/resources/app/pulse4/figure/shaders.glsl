// Shadery figuríny pro OpenGL ES 2.0. Části odděluje řádek "//# název"; "light" se vkládá do obou povrchů.
//# light
uniform vec3 eye;
uniform vec3 key;
uniform vec3 rim;
uniform vec3 fill;
vec3 shade(vec3 base, vec3 n, vec3 p, float gloss, float rimAmount, float open) {
  vec3 v = normalize(eye - p);
  float k = clamp((dot(n, key) + 0.25) / 1.25, 0.0, 1.0);
  k = mix(k * k, k, 0.55);
  vec3 ambient = mix(vec3(0.13, 0.16, 0.22), vec3(0.34, 0.38, 0.46), n.y * 0.5 + 0.5) * open;
  vec3 c = base * (ambient + vec3(1.02, 1.0, 0.98) * k * 0.86 * (0.45 + 0.55 * open) + vec3(0.10, 0.12, 0.16) * clamp(dot(n, fill), 0.0, 1.0));
  c += vec3(0.9, 0.95, 1.0) * pow(max(dot(n, normalize(key + v)), 0.0), mix(12.0, 60.0, gloss)) * gloss * 0.55;
  float edge = 1.0 - max(dot(n, v), 0.0);
  float side = clamp(dot(n, rim) * 1.3 + 0.1, 0.0, 1.0);
  return c + vec3(0.16, 0.72, 0.70) * smoothstep(0.35, 0.9, open) * (pow(edge, 2.4) * side * 0.95 + side * side * 0.05) * rimAmount;
}
vec3 tone(vec3 c) { return pow(clamp(c / (1.0 + 0.18 * c), 0.0, 1.0), vec3(0.74)); }
//# body.vert
uniform mat4 view;
uniform vec4 bones[54];
attribute vec3 position;
attribute vec3 normal;
attribute vec4 joint;
attribute vec4 weight;
attribute vec4 effect;
attribute vec4 mark;
varying vec3 vNormal;
varying vec3 vPoint;
varying vec4 vEffect;
varying vec4 vMark;
vec3 turn(vec4 q, vec3 v) { return v + 2.0 * cross(q.xyz, cross(q.xyz, v) + q.w * v); }
vec3 moved(vec4 q, vec4 d, vec3 v) { return turn(q, v) + 2.0 * (q.w * d.xyz - d.w * q.xyz + cross(q.xyz, d.xyz)); }
void main() {
  vec4 first = bones[int(joint.x + 0.5) * 2];
  vec4 r = vec4(0.0);
  vec4 d = vec4(0.0);
  vec3 straight = vec3(0.0);
  for (int i = 0; i < 4; i++) {
    float j = i == 0 ? joint.x : i == 1 ? joint.y : i == 2 ? joint.z : joint.w;
    float w = i == 0 ? weight.x : i == 1 ? weight.y : i == 2 ? weight.z : weight.w;
    int b = int(j + 0.5) * 2;
    straight += moved(bones[b], bones[b + 1], position) * w;
    if (dot(first, bones[b]) < 0.0) w = -w;
    r += bones[b] * w;
    d += bones[b + 1] * w;
  }
  float s = 1.0 / length(r);
  r *= s;
  d *= s;
  // Samotné kvaterniony v podpaží a v tříslech kůži nafouknou, samotný průměr ji zbortí; směs drží tvar (stejně jako Skin).
  vec3 p = mix(moved(r, d, position), straight, 0.8);
  vNormal = turn(r, normal);
  vPoint = p;
  vEffect = effect;
  vMark = mark;
  gl_Position = view * vec4(p, 1.0);
}
//# body.frag
varying vec3 vNormal;
varying vec3 vPoint;
varying vec4 vEffect;
varying vec4 vMark;
void main() {
  vec3 suit = vec3(0.098, 0.106, 0.135);
  float cloth = smoothstep(-0.0015, 0.0015, vMark.x);
  vec3 b = mix(vec3(0.70, 0.71, 0.735), suit, cloth);
  b = mix(b, suit * 0.55, smoothstep(0.0035, 0.0005, abs(vMark.x - 0.001)) * 0.8);
  b = mix(b, suit * 0.35, smoothstep(0.003, 0.0008, abs(vMark.z)) * 0.9);
  b = mix(b, suit * 1.6, smoothstep(0.0012, 0.0004, abs(vMark.z - 0.016)) * 0.5);
  if (vMark.y > 0.5) b = mix(vec3(0.075, 0.082, 0.100), vec3(0.17, 0.185, 0.21), clamp(vMark.y - 1.0, 0.0, 1.0));
  vec3 color = vec3(1.05, 0.10, 0.20);
  float depth = vEffect.x;
  float strength = 1.0;
  if (vEffect.y > depth) { depth = vEffect.y; color = vec3(1.1, 0.50, 0.09); }
  if (vEffect.z > depth) { depth = vEffect.z; color = vec3(0.72, 0.60, 0.30); strength = 0.82; }
  if (vEffect.w > depth) { depth = vEffect.w; color = vec3(0.10, 0.55, 1.05); strength = 1.0; }
  float lit = smoothstep(-0.003, 0.003, depth);
  b = mix(b, color * (1.0 - 0.30 * smoothstep(0.016, 0.0, depth)), lit * strength);
  vec3 c = shade(b, normalize(vNormal), vPoint, mix(0.10, 0.22, cloth), mix(1.0, 0.7, cloth), vMark.w) + color * lit * 0.10;
  gl_FragColor = vec4(tone(c), 1.0);
}
//# gear.vert
uniform mat4 view;
uniform mat4 place;
attribute vec3 position;
attribute vec3 normal;
attribute vec4 paint;
varying vec3 vNormal;
varying vec3 vPoint;
varying vec4 vPaint;
void main() {
  vec4 p = place * vec4(position, 1.0);
  // Válec se protahuje jen podél své osy a tam má normálu nulovou, takže stačí stejná matice.
  vNormal = (place * vec4(normal, 0.0)).xyz;
  vPoint = p.xyz;
  vPaint = paint;
  gl_Position = view * p;
}
//# gear.frag
varying vec3 vNormal;
varying vec3 vPoint;
varying vec4 vPaint;
void main() { gl_FragColor = vec4(tone(shade(vPaint.rgb, normalize(vNormal), vPoint, vPaint.a, 0.45, 1.0)), 1.0); }
//# floor.vert
uniform mat4 view;
uniform vec3 center;
attribute vec2 corner;
varying vec3 vPoint;
void main() {
  vPoint = vec3(center.x + corner.x * 1.9, 0.0, center.z + corner.y * 1.9);
  gl_Position = view * vec4(vPoint, 1.0);
}
//# floor.frag
uniform vec3 center;
uniform vec3 background;
uniform vec4 shadows[20];
varying vec3 vPoint;
void main() {
  float d = length(vPoint.xz - center.xz) / 1.9;
  float s = 1.0;
  for (int i = 0; i < 20; i++) {
    vec3 v = shadows[i].xyz - vPoint;
    float l = max(dot(v, v), 0.0001);
    s *= 1.0 - 0.75 * clamp(shadows[i].w * shadows[i].w / l * max(v.y, 0.0) / sqrt(l) * 1.5, 0.0, 1.0);
  }
  vec3 c = mix(background + vec3(0.042, 0.044, 0.045), background, smoothstep(0.15, 1.0, d));
  gl_FragColor = vec4(c * mix(0.35 + 0.65 * s, 1.0, smoothstep(0.6, 1.0, d)), 1.0);
}
