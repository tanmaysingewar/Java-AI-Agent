const input = 'Pbatenghyngvbaf ba ohvyqvat n pbqr-rqvgvat ntrag!';

function rot13(str) {
  // Shift only letters so spaces, punctuation, and hyphens stay in place.
  return str.replace(/[a-zA-Z]/g, (char) => {
    // Use the alphabet's starting code to preserve case, then wrap after Z or z.
    const base = char <= 'Z' ? 65 : 97;
    return String.fromCharCode(((char.charCodeAt(0) - base + 13) % 26) + base);
  });
}

console.log(rot13(input));
