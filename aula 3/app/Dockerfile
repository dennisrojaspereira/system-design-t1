FROM golang:1.26-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
# Pré-compila as dependências nesta camada: mexer no código rebuilda em segundos.
RUN CGO_ENABLED=0 go build github.com/jackc/pgx/v5/pgxpool github.com/redis/go-redis/v9 github.com/coder/websocket \
    github.com/prometheus/client_golang/prometheus/promauto github.com/prometheus/client_golang/prometheus/promhttp
COPY . .
RUN CGO_ENABLED=0 go build -o /social .

FROM alpine:3.20
# No PATH: `docker compose exec api social viral` funciona até no Git Bash do Windows,
# que reescreve argumentos começando com "/".
COPY --from=build /social /usr/local/bin/social
EXPOSE 8080 8082
ENTRYPOINT ["social"]
