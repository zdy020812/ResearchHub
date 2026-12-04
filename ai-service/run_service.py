from config import environment
if __name__=='__main__':
    import os
    values=environment()
    for key,value in values.items():os.environ.setdefault(key,value)
    import uvicorn
    uvicorn.run('service:app',host='127.0.0.1',port=int(values.get('AI_SERVICE_PORT','18100')),access_log=False)
