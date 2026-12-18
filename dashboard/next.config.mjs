export default {
  poweredByHeader:false,
  async headers(){
    return [{source:'/:path*',headers:[
      {key:'Cache-Control',value:'private, no-store, max-age=0, must-revalidate'},
      {key:'Referrer-Policy',value:'no-referrer'},
      {key:'X-Frame-Options',value:'DENY'},
      {key:'Content-Security-Policy',value:"frame-ancestors 'none'; object-src 'none'; base-uri 'none'"},
      {key:'Permissions-Policy',value:'camera=(self), microphone=(self), geolocation=(self)'}
    ]}]
  }
}
