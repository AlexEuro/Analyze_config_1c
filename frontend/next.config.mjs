const backend = process.env.METAVISION_BACKEND ?? "http://localhost:8080";

/** @type {import('next').NextConfig} */
const nextConfig = {
  async rewrites() {
    return [
      {
        source: "/api/metavision/:path*",
        destination: `${backend}/api/:path*`
      }
    ];
  }
};

export default nextConfig;
