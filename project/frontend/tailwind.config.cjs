module.exports = {
  content: ["./index.html", "./src/**/*.{ts,tsx}"],
  theme: { extend: { colors: {
    background: "hsl(var(--background))", foreground: "hsl(var(--foreground))",
    border: "hsl(var(--border))", primary: "hsl(var(--primary))",
    "primary-foreground": "hsl(var(--primary-foreground))",
  } } },
};
