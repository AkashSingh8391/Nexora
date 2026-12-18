/** @type {import('tailwindcss').Config} */
// Design system: every value resolves to a CSS custom property defined in
// src/styles/tokens.css, which is the code half of the Figma ⇄ code token
// mirror (figma/01-DESIGN-SYSTEM/tokens.json). Change a token in one place,
// it propagates here. See figma/06-SYSTEM-PARITY.md for the change process.
export default {
  content: ['./index.html', './src/**/*.{js,ts,jsx,tsx}'],
  theme: {
    extend: {
      colors: {
        // Brand (per-firm overridable block only)
        brand: {
          50: 'var(--color-brand-50)',
          100: 'var(--color-brand-100)',
          500: 'var(--color-brand-500)',
          600: 'var(--color-brand-600)',
          900: 'var(--color-brand-900)',
        },
        // Neutrals (fixed)
        slate: {
          50: 'var(--color-slate-50)',
          100: 'var(--color-slate-100)',
          200: 'var(--color-slate-200)',
          400: 'var(--color-slate-400)',
          500: 'var(--color-slate-500)',
          600: 'var(--color-slate-600)',
          700: 'var(--color-slate-700)',
          900: 'var(--color-slate-900)',
        },
        // Semantic status (fixed — never per-firm)
        success: 'var(--color-success)',
        warning: 'var(--color-warning)',
        danger: 'var(--color-danger)',
        info: 'var(--color-info)',
        // Surfaces
        surface: {
          canvas: 'var(--color-surface-canvas)',
          card: 'var(--color-surface-card)',
          subtle: 'var(--color-surface-subtle)',
        },
        // Text roles
        ink: {
          DEFAULT: 'var(--color-text-primary)',
          secondary: 'var(--color-text-secondary)',
          muted: 'var(--color-text-muted)',
          onbrand: 'var(--color-text-on-brand)',
        },
        // Borders
        line: {
          DEFAULT: 'var(--color-border-default)',
          strong: 'var(--color-border-strong)',
          focus: 'var(--color-border-focus)',
        },
      },
      fontFamily: {
        sans: ['var(--font-sans)'],
        mono: ['var(--font-mono)'],
      },
      fontSize: {
        xs: ['var(--text-xs)', { lineHeight: '16px' }],
        sm: ['var(--text-sm)', { lineHeight: '20px' }],
        base: ['var(--text-base)', { lineHeight: '24px' }],
        lg: ['var(--text-lg)', { lineHeight: '28px' }],
      },
      spacing: {
        // 4pt grid — matches Figma space/1..16
        1: 'var(--space-1)',
        2: 'var(--space-2)',
        3: 'var(--space-3)',
        4: 'var(--space-4)',
        5: 'var(--space-5)',
        6: 'var(--space-6)',
        8: 'var(--space-8)',
        10: 'var(--space-10)',
        12: 'var(--space-12)',
        16: 'var(--space-16)',
      },
      borderRadius: {
        sm: 'var(--radius-sm)',
        md: 'var(--radius-md)',
        lg: 'var(--radius-lg)',
        full: 'var(--radius-full)',
      },
      transitionDuration: {
        fast: 'var(--motion-fast)',
        base: 'var(--motion-base)',
      },
      transitionTimingFunction: {
        ease: 'var(--motion-ease)',
      },
      boxShadow: {
        sm: '0 1px 2px 0 rgb(15 23 42 / 0.05)',
        md: '0 4px 6px -1px rgb(15 23 42 / 0.08), 0 2px 4px -2px rgb(15 23 42 / 0.06)',
        lg: '0 12px 24px -4px rgb(15 23 42 / 0.12)',
      },
      keyframes: {
        // Security surfaces never animate these; respect prefers-reduced-motion.
        shimmer: {
          '0%': { backgroundPosition: '-200px 0' },
          '100%': { backgroundPosition: '200px 0' },
        },
        fadein: {
          from: { opacity: '0' },
          to: { opacity: '1' },
        },
        slidein: {
          from: { opacity: '0', transform: 'translateY(4px)' },
          to: { opacity: '1', transform: 'translateY(0)' },
        },
        'spin-slow': {
          from: { transform: 'rotate(0deg)' },
          to: { transform: 'rotate(360deg)' },
        },
      },
      animation: {
        shimmer: 'shimmer 1.2s linear infinite',
        fadein: 'fadein var(--motion-base) var(--motion-ease)',
        slidein: 'slidein var(--motion-base) var(--motion-ease)',
        'spin-slow': 'spin-slow 1s linear infinite',
      },
    },
  },
  plugins: [],
};
