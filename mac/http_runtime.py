"""Shared Flask serving configuration for the two local web services."""

def create_server(app, host, port):
    from werkzeug.serving import WSGIRequestHandler, make_server

    class RequestHandler(WSGIRequestHandler):
        def setup(self):
            super().setup()
            self.connection.settimeout(4)

        def log_request(self, code="-", size="-"):
            if self.path.partition("?")[0] not in ("/data", "/twin"):
                super().log_request(code, size)

    return make_server(host, port, app, threaded=True, request_handler=RequestHandler)
