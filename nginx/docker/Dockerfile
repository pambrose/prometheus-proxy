# Pinned by digest, which Dependabot updates with the tag, as the nginx demo and the container suite pin the same image
FROM nginx:1.31-alpine@sha256:25a0ee122bb000ec1286aa01f6dd34c8e01fb1a2c730e723398c513093cdc2c8
# Patch base-image Alpine OS packages (libxml2, xz-libs, openssl and the like have been flagged before). An upstream
# nginx tag can ship unpatched revisions for a while; apk upgrade pulls the patched ones from the same Alpine branch.
RUN apk upgrade --no-cache
COPY ./nginx.conf /etc/nginx/conf.d/default.conf

EXPOSE 50440
