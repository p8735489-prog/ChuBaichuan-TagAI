# Third-party notices

## llama.cpp
On-device GGUF inference is provided by llama.cpp (fetched at build time, tag `b12845`, linked statically into `libcuellama.so`).

MIT License — Copyright (c) 2023-2026 The ggml authors

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

## PocketPal AI (reference only)
The integration approach (llama.cpp via a mobile binding, chat templates from the GGUF, model switcher UX) was studied from PocketPal AI (MIT). No PocketPal source code is included.

## Agora
UI motion and layout in the chat composer (circular send button with colour / icon cross-fade, pill-shaped composer with an in-bar model selector) are adapted from Agora (https://github.com/newo-ether/Agora), GPL-3.0. This project is GPL-3.0 as well, so the adaptation is permitted; Agora's copyright notices and license terms apply to the adapted parts.
