/* eslint-env node */
// Lint runs with --max-warnings 0, so every rule here is a gate.
// Legacy panels (Overview, Controls, ...) predate strict typing and still use
// `any`; the V8 fleet code, its services and the mock server are held to the
// stricter override below so the new surface stays typed end to end.
module.exports = {
  root: true,
  env: { browser: true, es2020: true },
  extends: [
    'eslint:recommended',
    'plugin:@typescript-eslint/recommended',
    'plugin:react-hooks/recommended',
  ],
  ignorePatterns: ['dist', 'node_modules', '.eslintrc.cjs'],
  parser: '@typescript-eslint/parser',
  plugins: ['react-refresh'],
  rules: {
    'react-refresh/only-export-components': ['warn', { allowConstantExport: true }],
    '@typescript-eslint/no-explicit-any': 'off',
  },
  overrides: [
    {
      files: [
        'src/components/fleet/**/*.{ts,tsx}',
        'src/services/fleetApi.ts',
        'src/types/fleet.ts',
        'src/hooks/**/*.ts',
        'mock/**/*.ts',
      ],
      rules: {
        '@typescript-eslint/no-explicit-any': 'error',
        '@typescript-eslint/consistent-type-imports': 'error',
      },
    },
    {
      files: ['mock/**/*.ts', 'vite.config.ts', 'vitest.setup.ts'],
      env: { node: true },
    },
    {
      files: ['**/*.test.{ts,tsx}'],
      rules: {
        'react-refresh/only-export-components': 'off',
        // vi.mock(importOriginal<typeof import('...')>) needs the import() type form.
        '@typescript-eslint/consistent-type-imports': ['error', { disallowTypeAnnotations: false }],
      },
    },
  ],
}
