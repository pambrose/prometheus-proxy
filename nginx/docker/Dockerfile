# Pinned by digest, which Dependabot updates with the tag, as the nginx demo and the container suite pin the same image
FROM nginx:1.31-alpine@sha256:7fc0fb4af7bf006aeb31aea88069976060f8f0a0a86b667126742cc17f4e31ae
# Patch base-image Alpine OS packages (libxml2, xz-libs, openssl and the like have been flagged before). An upstream
# nginx tag can ship unpatched revisions for a while; apk upgrade pulls the patched ones from the same Alpine branch.
RUN apk upgrade --no-cache
COPY ./nginx.conf /etc/nginx/conf.d/default.conf

EXPOSE 50440
