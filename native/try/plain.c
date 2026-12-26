float arcadedb_vector_dot(const float *a, const float *b, int n) { float s = 0; for (int i = 0; i < n; i++) s += a[i] * b[i]; return s; }
float arcadedb_vector_l2(const float *a, const float *b, int n) { float s = 0; for (int i = 0; i < n; i++) { float d = a[i] - b[i]; s += d * d; } return s; }
void arcadedb_vector_cosine(const float *a, const float *b, int n, float *out) { float s = 0, x = 0, y = 0; for (int i = 0; i < n; i++) { s += a[i] * b[i]; x += a[i] * a[i]; y += b[i] * b[i]; } out[0] = s; out[1] = x; out[2] = y; }
