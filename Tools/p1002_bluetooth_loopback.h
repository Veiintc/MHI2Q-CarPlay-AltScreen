/* Reject sockets which QNX connected back to their own local TCP port. */
static int bridge_has_distinct_local_port(int fd, const struct SockAddrIn *endpoint)
{
    struct SockAddrIn local;
    u32 length = sizeof(local);

    return GETSOCKNAME(fd, &local, &length) == 0 &&
           length == sizeof(local) && local.family == endpoint->family &&
           (local.port_hi != endpoint->port_hi || local.port_lo != endpoint->port_lo);
}
