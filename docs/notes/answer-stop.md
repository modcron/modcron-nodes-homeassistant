# The largest answer read: 60 MB

An answer that is one long text can end the server while it is parsed, because the parser's working
copy of the text is not counted against the working memory. Ordinary answers therefore stop at 60 MB.

Measured on a server with a 512 MB heap, with single-text JSON answers, through another plugin that
reads answers with the same plugin kit client:

- an answer of up to 75 MB was delivered 3 of 3 times on an idle server;
- an answer of 95 MB ended the server.

60 MB leaves room for other work.
