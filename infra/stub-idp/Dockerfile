# Local SSO identity-provider stub for the E2E stack (issue 623). The RSA key and the
# self-signed certificate are generated at container startup with openssl, so no key material is
# baked into the image or committed to the repository.
FROM node:26-alpine
RUN apk add --no-cache openssl
WORKDIR /app
COPY stub-idp.mjs ./
ENV NODE_ENV=production
USER node
EXPOSE 9095
CMD ["node", "stub-idp.mjs"]
